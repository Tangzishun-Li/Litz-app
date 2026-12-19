//! Fixed origins mirror URLS + quota in selfhost/gateway.py. No phone credentials.
use super::{
    gateway::Window,
    net::{self, Result, INVALID},
    now, valid_time,
};
use chrono::{DateTime, NaiveDateTime};
use reqwest::header::{self, HeaderValue};
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub(super) enum Provider {
    #[default]
    DeepSeek,
    Go,
    Glm,
    MiniMax,
    Mimo,
}

impl Provider {
    pub const ALL: [Self; 5] = [
        Self::DeepSeek,
        Self::Go,
        Self::Glm,
        Self::MiniMax,
        Self::Mimo,
    ];

    pub fn name(self) -> &'static str {
        match self {
            Self::DeepSeek => "DeepSeek",
            Self::Go => "OpenCode Go",
            Self::Glm => "GLM",
            Self::MiniMax => "MiniMax",
            Self::Mimo => "MiMo Token Plan",
        }
    }

    pub fn url(self) -> &'static str {
        match self {
            Self::DeepSeek => "https://api.deepseek.com/user/balance",
            Self::Go => "https://opencode.ai/inference/go/v1/usage",
            Self::Glm => "https://open.bigmodel.cn/api/monitor/usage/quota/limit",
            Self::MiniMax => "https://www.minimaxi.com/v1/token_plan/remains",
            Self::Mimo => "https://token-plan-cn.xiaomimimo.com/v1/platform/token_plan",
        }
    }

    fn request(self, key: &str) -> Result<reqwest::RequestBuilder> {
        if key.is_empty() || key.len() > 4096 || !key.bytes().all(|c| c.is_ascii_graphic()) {
            return Err("请输入有效的 API Key");
        }
        let prefix = if self == Self::Glm { "" } else { "Bearer " };
        let mut auth = HeaderValue::from_str(&format!("{prefix}{key}")).map_err(|_| INVALID)?;
        auth.set_sensitive(true);
        Ok(net::client()?
            .get(self.url())
            .header(header::AUTHORIZATION, auth)
            .header(header::CONTENT_TYPE, "application/json")
            .header(header::USER_AGENT, "Litz/5.0"))
    }

    pub async fn fetch(self, key: &str) -> Result<Reading> {
        let data = net::read(self.request(key)?, 262144).await?;
        self.decode(&data)
    }

    fn decode(self, data: &Value) -> Result<Reading> {
        let mut reading = Reading {
            measured_at: Some(now()),
            ..Reading::default()
        };
        let windows = &mut reading.windows;
        match self {
            Self::DeepSeek => {
                let mut amounts = Vec::new();
                for row in data["balance_infos"].as_array().ok_or(INVALID)? {
                    let balance = row["total_balance"].as_str().ok_or(INVALID)?;
                    let unit = row["currency"].as_str().ok_or(INVALID)?;
                    if !valid_balance(balance, unit) || amounts.len() >= 16 {
                        return Err(INVALID);
                    }
                    amounts.push((balance, unit));
                }
                amounts.sort_by_key(|(_, unit)| *unit != "CNY");
                let (value, unit) = amounts.first().ok_or(INVALID)?;
                reading.balance = value.to_string();
                reading.currency = unit.to_string();
                reading.detail = amounts
                    .iter()
                    .skip(1)
                    .map(|(v, u)| format!("{v} {u}"))
                    .collect::<Vec<_>>()
                    .join(" · ");
            }
            Self::Go => {
                for (key, label) in [("rolling", "5h"), ("weekly", "7d"), ("monthly", "月度")] {
                    let row = &data["usage"][key];
                    if row.is_null() {
                        continue;
                    }
                    let at = row["resetsAt"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .map(|s| {
                            DateTime::parse_from_rfc3339(s)
                                .map_err(|_| INVALID)
                                .map(|dt| dt.timestamp())
                        })
                        .transpose()?;
                    windows.push(Window {
                        label: label.into(),
                        remaining: 100. - percent(&row["percent"])?,
                        resets_at: at,
                    });
                }
            }
            Self::Glm => {
                let limits = data["data"]["limits"].as_array().ok_or(INVALID)?;
                let single = limits
                    .iter()
                    .filter(|r| r["type"] == "TOKENS_LIMIT")
                    .count()
                    == 1;
                for (i, row) in limits.iter().enumerate() {
                    let label = match row["type"].as_str() {
                        Some("TOKENS_LIMIT") if single => "5h".into(),
                        Some("TOKENS_LIMIT") => format!("Token 周期 {}", i + 1),
                        Some("TIME_LIMIT") => "MCP 月度".into(),
                        _ => continue,
                    };
                    windows.push(Window {
                        label,
                        remaining: 100. - percent(&row["percentage"])?,
                        resets_at: epoch(&row["nextResetTime"]),
                    });
                }
            }
            Self::MiniMax => {
                let records = data["model_remains"].as_array().ok_or(INVALID)?;
                for (index, row) in records.iter().enumerate() {
                    for (key, end, label) in [
                        ("current_interval_remaining_percent", "end_time", "本期"),
                        (
                            "current_weekly_remaining_percent",
                            "weekly_end_time",
                            "本周",
                        ),
                    ] {
                        if row[key].is_null() {
                            continue;
                        }
                        let label = if records.len() == 1 {
                            label.into()
                        } else {
                            format!("模型 {} · {label}", index + 1)
                        };
                        windows.push(Window {
                            label,
                            remaining: percent(&row[key])?,
                            resets_at: epoch(&row[end]),
                        });
                    }
                }
                windows.sort_by(|a, b| a.remaining.total_cmp(&b.remaining));
                windows.truncate(12);
            }
            Self::Mimo => {
                let total = data["quota"]["total_credits"].as_i64().ok_or(INVALID)?;
                let left = data["quota"]["remaining_credits"].as_i64().ok_or(INVALID)?;
                if total <= 0 || !(0..=total).contains(&left) {
                    return Err(INVALID);
                }
                let end = data["period"]["end_at"]
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .map(|s| {
                        NaiveDateTime::parse_from_str(&s.replace(' ', "T"), "%Y-%m-%dT%H:%M:%S%.f")
                            .map_err(|_| INVALID)
                            .map(|dt| dt.and_utc().timestamp())
                    })
                    .transpose()?;
                windows.push(Window {
                    label: "周期".into(),
                    remaining: left as f64 / total as f64 * 100.,
                    resets_at: end,
                });
                reading.detail = format!("剩余 {left} / {total} 积分");
            }
        }
        if !reading.valid() || (reading.windows.is_empty() && reading.balance.is_empty()) {
            return Err("未获得有效额度，请核对密钥、所属地区与套餐类型");
        }
        Ok(reading)
    }
}

fn percent(value: &Value) -> Result<f64> {
    value
        .as_f64()
        .or_else(|| value.as_str()?.parse().ok())
        .filter(|v| (0.0..=100.).contains(v))
        .ok_or(INVALID)
}

fn epoch(value: &Value) -> Option<i64> {
    let n = value.as_i64().or_else(|| value.as_str()?.parse().ok())?;
    (n > 0).then_some(if n > 100_000_000_000 { n / 1000 } else { n })
}

fn valid_balance(balance: &str, currency: &str) -> bool {
    let digits =
        |part: &str| (1..=18).contains(&part.len()) && part.bytes().all(|c| c.is_ascii_digit());
    let value = balance.strip_prefix('-').unwrap_or(balance);
    currency.len() == 3
        && currency.bytes().all(|c| c.is_ascii_uppercase())
        && value
            .split_once('.')
            .map_or_else(|| digits(value), |(a, b)| digits(a) && digits(b))
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub(super) struct Reading {
    pub measured_at: Option<i64>,
    pub windows: Vec<Window>,
    pub balance: String,
    pub currency: String,
    #[serde(rename = "providerDetail")]
    pub detail: String,
}

impl Reading {
    pub fn valid(&self) -> bool {
        self.measured_at.is_none_or(valid_time)
            && self.windows.len() <= 12
            && self.windows.iter().all(Window::valid)
            && (self.balance.is_empty() || valid_balance(&self.balance, &self.currency))
            && (self.measured_at.is_some() || self.windows.is_empty() && self.balance.is_empty())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn fixed_origins_and_scoped_headers() {
        for provider in Provider::ALL {
            let request = provider.request("fixture-key").unwrap().build().unwrap();
            assert_eq!(request.url().as_str(), provider.url());
            let header = &request.headers()[header::AUTHORIZATION];
            assert!(header.is_sensitive());
            assert_eq!(
                header,
                if provider == Provider::Glm {
                    "fixture-key"
                } else {
                    "Bearer fixture-key"
                }
            );
            assert!(provider.request("has\nnewline").is_err());
        }
    }

    #[test]
    fn all_five_sources_use_the_right_percent_direction_and_time_units() {
        let data = json!({"balance_infos":[{"total_balance":"-1.20","currency":"USD"},{"total_balance":"2.345","currency":"CNY"}]});
        let balance = Provider::DeepSeek.decode(&data).unwrap();
        assert_eq!(
            (balance.balance.as_str(), balance.detail.as_str()),
            ("2.345", "-1.20 USD")
        );
        let go = Provider::Go
            .decode(
                &json!({"usage":{"rolling":{"percent":32.5,"resetsAt":"2030-01-01T00:00:00Z"}}}),
            )
            .unwrap();
        assert_eq!(go.windows[0].remaining, 67.5);
        let glm = Provider::Glm.decode(&json!({"data":{"limits":[{"type":"TOKENS_LIMIT","percentage":21,"nextResetTime":1893456000000_i64}]}})).unwrap();
        assert_eq!(glm.windows[0].remaining, 79.);
        assert_eq!(glm.windows[0].resets_at, go.windows[0].resets_at);
        let mini = Provider::MiniMax.decode(&json!({"model_remains":[{"current_interval_remaining_percent":35.5,"current_weekly_remaining_percent":10}]})).unwrap();
        assert_eq!(mini.windows[0].remaining, 10.);
        let mimo = Provider::Mimo.decode(&json!({"quota":{"remaining_credits":2,"total_credits":10},"period":{"end_at":"2030-01-01 00:00:00"}})).unwrap();
        assert_eq!(mimo.windows[0].remaining, 20.);
        assert_eq!(mimo.windows[0].resets_at, go.windows[0].resets_at);
        for provider in Provider::ALL {
            assert!(provider.decode(&json!({})).is_err());
        }
        assert!(Provider::Go
            .decode(&json!({"usage":{"rolling":{"percent":130}}}))
            .is_err());
        assert!(!valid_balance("1e5", "USD"));
    }
}
