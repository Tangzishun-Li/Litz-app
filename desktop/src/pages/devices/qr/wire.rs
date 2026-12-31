//! The scanning phone chooses its own bound server. The desktop never puts
//! an address, credential, grant or check code in the visible QR payload.
use super::super::{gateway, net, Credentials};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use net::Result;
use reqwest::{header, Client, RequestBuilder};
use serde::{de::DeserializeOwned, Deserialize, Deserializer, Serialize};
use zeroize::Zeroizing;

const INVALID: &str = "无法核实扫码回执，未更改连接";
const GONE: &str = "此码已失效，请在手机核对授权后重试";
const LIMIT: usize = 2048;
pub(super) const MAX_TTL: u16 = 120;

fn secret<'de, D: Deserializer<'de>>(input: D) -> std::result::Result<Zeroizing<String>, D::Error> {
    String::deserialize(input).map(Zeroizing::new)
}

fn explicit_bool<'de, D: Deserializer<'de>>(
    input: D,
) -> std::result::Result<Option<bool>, D::Error> {
    bool::deserialize(input).map(Some)
}

fn lower_hex(value: &str, count: usize) -> bool {
    value.len() == count
        && value
            .bytes()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Ticket {
    v: u8,
    status: String,
    id: String,
    #[serde(deserialize_with = "secret")]
    secret: Zeroizing<String>,
    pub(super) check: String,
    ttl: u16,
}

impl Ticket {
    fn checked(self) -> Result<Self> {
        let mut bytes = Zeroizing::new([0_u8; 32]);
        if self.v != 1
            || self.status != "pending"
            || self.ttl != MAX_TTL
            || !lower_hex(&self.id, 32)
            || self.check.len() != 6
            || !self.check.bytes().all(|c| c.is_ascii_digit())
            || self.secret.len() != 43
            || URL_SAFE_NO_PAD
                .decode_slice(self.secret.as_bytes(), &mut bytes[..])
                .ok()
                != Some(32)
        {
            return Err(INVALID);
        }
        Ok(self)
    }

    pub(super) fn payload(&self) -> String {
        format!("litz-device:1:{}", self.id)
    }

    fn request(
        &self,
        client: &Client,
        origin: &str,
        action: &'static str,
    ) -> Result<RequestBuilder> {
        #[derive(Serialize)]
        struct Request<'a> {
            v: u8,
            action: &'static str,
            id: &'a str,
            secret: &'a str,
        }
        Ok(endpoint(client, origin)?.json(&Request {
            v: 1,
            action,
            id: &self.id,
            secret: self.secret.as_str(),
        }))
    }

    pub(super) async fn poll(&self, client: &Client, origin: &str) -> Result<Poll> {
        let response: Poll = read(self.request(client, origin, "poll")?).await?;
        response.checked()
    }

    pub(super) async fn cancel(&self, client: &Client, origin: &str) -> Result<()> {
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Reply {
            v: u8,
            status: String,
        }
        let reply: Reply = read(self.request(client, origin, "cancel")?).await?;
        (reply.v == 1 && reply.status == "cancelled")
            .then_some(())
            .ok_or(INVALID)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Receipt {
    v: u8,
    device: String,
    grants: Vec<String>,
    #[serde(deserialize_with = "secret")]
    token: Zeroizing<String>,
    #[serde(rename = "booksOnly", default, deserialize_with = "explicit_bool")]
    books_only: Option<bool>,
}

impl Receipt {
    pub(super) fn authorize(mut self, origin: &str) -> Result<(Credentials, gateway::Access)> {
        if self.v != 2
            || !lower_hex(&self.device, 16)
            || self.books_only != self.grants.is_empty().then_some(true)
        {
            return Err(INVALID);
        }
        let grants = gateway::checked_grants(self.grants).map_err(|_| INVALID)?;
        let keys = Credentials::Read {
            origin: origin.to_owned(),
            token: std::mem::take(&mut *self.token),
        };
        keys.checked().map_err(|_| INVALID)?;
        Ok((
            keys,
            gateway::Access {
                device: self.device,
                grants,
            },
        ))
    }
}

#[derive(Deserialize)]
#[serde(tag = "status", rename_all = "lowercase", deny_unknown_fields)]
pub(super) enum Poll {
    Pending {
        v: u8,
        ttl: u16,
    },
    Scanned {
        v: u8,
        ttl: u16,
    },
    Approved {
        v: u8,
        #[serde(deserialize_with = "object_receipt")]
        receipt: Receipt,
    },
    Expired {
        v: u8,
    },
    Denied {
        v: u8,
    },
}

// A normal derived struct also accepts positional arrays. Require named
// receipt fields and let serde retain its duplicate-field checks.
fn object_receipt<'de, D: Deserializer<'de>>(input: D) -> std::result::Result<Receipt, D::Error> {
    struct Object;
    impl<'de> serde::de::Visitor<'de> for Object {
        type Value = Receipt;
        fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            f.write_str("a device receipt object")
        }
        fn visit_map<M: serde::de::MapAccess<'de>>(
            self,
            map: M,
        ) -> std::result::Result<Receipt, M::Error> {
            Receipt::deserialize(serde::de::value::MapAccessDeserializer::new(map))
        }
    }
    input.deserialize_map(Object)
}

impl Poll {
    fn checked(self) -> Result<Self> {
        match self {
            Self::Pending {
                v: 1,
                ttl: 1..=MAX_TTL,
            }
            | Self::Scanned {
                v: 1,
                ttl: 1..=MAX_TTL,
            }
            | Self::Approved { v: 1, .. }
            | Self::Expired { v: 1 }
            | Self::Denied { v: 1 } => Ok(self),
            _ => Err(INVALID),
        }
    }
}

fn endpoint(client: &Client, origin: &str) -> Result<RequestBuilder> {
    if gateway::origin(origin)? != origin {
        return Err(INVALID);
    }
    // net::send supplies Cache-Control: no-store and disables content encoding.
    Ok(client
        .post(format!("{origin}/pulse-edge/desktop/qr"))
        .header(header::ACCEPT, "application/json"))
}

fn create_request(client: &Client, origin: &str) -> Result<RequestBuilder> {
    let platform = match std::env::consts::OS {
        "windows" => "windows",
        "macos" => "macos",
        "linux" => "linux",
        _ => return Err("此平台暂不支持扫码，请使用配对码"),
    };
    Ok(endpoint(client, origin)?.json(&serde_json::json!({
        "v": 1, "action": "create", "platform": platform,
    })))
}

pub(super) async fn create(client: &Client, origin: &str) -> Result<Ticket> {
    let ticket: Ticket = read(create_request(client, origin)?).await?;
    ticket.checked()
}

async fn read<T: DeserializeOwned>(request: RequestBuilder) -> Result<T> {
    let mut response = net::send(request).await?;
    match response.status().as_u16() {
        200 => {}
        300..=399 => return Err("请填写最终的 HTTPS 服务器地址"),
        401 | 403 => return Err("扫码未获授权，请在手机核对绑定"),
        404 | 405 => return Err("服务器暂不支持扫码，请使用配对码"),
        409 => return Err("请在手机核对设备名额和当前授权"),
        410 => return Err(GONE),
        429 => return Err("请求过于频繁，请稍后再试"),
        _ => return Err("扫码服务暂不可用，请稍后重试"),
    }
    if response.content_length().is_some_and(|n| n > LIMIT as u64) {
        return Err(INVALID);
    }
    let mut bytes = Zeroizing::new(Vec::new());
    while let Some(chunk) = response.chunk().await.map_err(|_| INVALID)? {
        if bytes.len() + chunk.len() > LIMIT {
            return Err(INVALID);
        }
        bytes.extend_from_slice(&chunk);
    }
    if bytes.iter().find(|c| !c.is_ascii_whitespace()) != Some(&b'{') {
        return Err(INVALID);
    }
    serde_json::from_slice(&bytes).map_err(|_| INVALID)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{json, Value};

    const ORIGIN: &str = "https://desktop.example.invalid:8443";

    fn issued() -> Value {
        json!({
            "v": 1, "status": "pending", "id": "a".repeat(32),
            "secret": URL_SAFE_NO_PAD.encode([7u8; 32]), "check": "001234", "ttl": 120,
        })
    }

    fn ticket(value: Value) -> Result<Ticket> {
        serde_json::from_value::<Ticket>(value)
            .map_err(|_| INVALID)?
            .checked()
    }

    #[test]
    fn visible_payload_is_only_the_fixed_prefix_and_session_id() {
        let ticket = ticket(issued()).unwrap();
        assert!(ticket.payload() == format!("litz-device:1:{}", "a".repeat(32)));
        let client = net::client().unwrap();
        for request in [
            create_request(&client, ORIGIN),
            ticket.request(&client, ORIGIN, "poll"),
            ticket.request(&client, ORIGIN, "cancel"),
        ] {
            let built = request.unwrap().build().unwrap();
            assert_eq!(built.method(), reqwest::Method::POST);
            assert_eq!(
                built.url().as_str(),
                format!("{ORIGIN}/pulse-edge/desktop/qr")
            );
            assert!(!built.headers().contains_key(header::AUTHORIZATION));
            assert!(!built
                .headers()
                .keys()
                .any(|k| k.as_str().starts_with("x-pulse-")));
            let body: Value =
                serde_json::from_slice(built.body().unwrap().as_bytes().unwrap()).unwrap();
            assert_eq!(body["v"], 1);
            assert!(body.get("check").is_none() && body.get("grants").is_none());
            if body["action"] == "create" {
                assert_eq!(body["platform"], std::env::consts::OS);
                assert!(body.get("id").is_none() && body.get("secret").is_none());
            } else {
                assert!(body["id"] == issued()["id"] && body["secret"] == issued()["secret"]);
            }
        }
        for bad in [
            "http://example.invalid",
            "https://example.invalid?test",
            "https://example.invalid/path",
        ] {
            assert!(create_request(&client, bad).is_err());
        }
    }

    #[test]
    fn reject_untrusted_ticket_fields_and_unbounded_waits() {
        for (field, value) in [
            ("id", json!("A".repeat(32))),
            ("ttl", json!(121)),
            ("v", json!(2)),
            ("check", json!("１２３４５６")),
            ("check", json!(123456)),
            ("secret", json!("!".repeat(43))),
            ("redirect", json!("https://example.invalid")),
        ] {
            let mut item = issued();
            item[field] = value;
            assert!(ticket(item).is_err());
        }
        for ttl in [0, 1, 120, 121] {
            let status =
                serde_json::from_value::<Poll>(json!({"v":1,"status":"scanned","ttl":ttl}))
                    .unwrap();
            assert_eq!(status.checked().is_ok(), (1..=120).contains(&ttl));
        }
    }

    fn authorization(receipt: Value) -> Result<gateway::Access> {
        let reply: Poll = serde_json::from_value(json!({
            "v":1, "status":"approved", "receipt":receipt,
        }))
        .map_err(|_| INVALID)?;
        let Poll::Approved { receipt, .. } = reply.checked()? else {
            return Err(INVALID);
        };
        let (credentials, access) = receipt.authorize(ORIGIN)?;
        assert!(matches!(credentials, Credentials::Read { .. }));
        assert_eq!(credentials.address(), ORIGIN);
        Ok(access)
    }

    #[test]
    fn only_the_phone_selected_v2_read_access_is_accepted() {
        let grant = json!({"v":2,"device":"1".repeat(16),"token":"Q".repeat(43),"grants":["monitor","details"]});
        assert_eq!(
            authorization(grant.clone()).unwrap().grants,
            ["details", "monitor"]
        );
        for (key, value) in [
            ("v", json!(1)),
            ("grants", json!(["details"])),
            ("grants", json!(["monitor", "monitor"])),
            ("grants", json!(["unknown"])),
            ("grants", json!([])),
            ("booksOnly", json!(true)),
            ("booksOnly", json!(false)),
            ("booksOnly", Value::Null),
            ("token", json!("Q".repeat(64))),
            ("device", json!("A".repeat(16))),
            ("extra", json!({})),
        ] {
            let mut malformed = grant.clone();
            malformed[key] = value;
            assert!(authorization(malformed).is_err());
        }
        assert!(authorization(json!([2, "1".repeat(16), ["monitor"], "Q".repeat(43)])).is_err());
        let mut books = grant;
        books["grants"] = json!([]);
        books["booksOnly"] = json!(true);
        assert!(authorization(books).unwrap().grants.is_empty());
    }
}
