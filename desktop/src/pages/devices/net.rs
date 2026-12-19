//! One foreground operation per panel. A detached task owns no Store and can never
//! mutate preferences or repopulate a cache after a page is disabled.
use std::{future::Future, sync::mpsc, time::Duration};

use reqwest::{header, Client, RequestBuilder, Response, Url};
use serde::de::DeserializeOwned;

pub(super) type Result<T> = std::result::Result<T, &'static str>;
pub(super) const INVALID: &str = "响应格式不正确，请核对服务与版本";
pub(super) const REVOKED: &str = "授权已失效或被拒绝，请核对授权";
const TRANSPORT: &str = "连接失败，请检查网络、证书和地址";
const STOPPED: &str = "查询已停止";

pub(super) struct Job<T> {
    rx: mpsc::Receiver<Result<T>>,
    _cancel: tokio::sync::oneshot::Sender<()>,
}

impl<T: Send + 'static> Job<T> {
    pub fn network(
        store: &super::Store,
        ctx: &egui::Context,
        work: impl Future<Output = Result<T>> + Send + 'static,
    ) -> Self {
        let preview = store.is_preview();
        Self::start(ctx, async move {
            if preview {
                return Err("界面预览不连接真实服务");
            }
            work.await
        })
    }

    pub fn start(
        ctx: &egui::Context,
        work: impl Future<Output = Result<T>> + Send + 'static,
    ) -> Self {
        let (tx, rx) = mpsc::channel();
        let (stop, mut stopped) = tokio::sync::oneshot::channel();
        let ctx = ctx.clone();
        let _ = std::thread::Builder::new()
            .name("litz-meter".into())
            .spawn(move || {
                let result = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(|_| STOPPED)
                    .and_then(|runtime| {
                        runtime.block_on(async {
                            let mut work = std::pin::pin!(work);
                            std::future::poll_fn(|cx| {
                                if std::pin::Pin::new(&mut stopped).poll(cx).is_ready() {
                                    return std::task::Poll::Ready(Err(STOPPED));
                                }
                                work.as_mut().poll(cx)
                            })
                            .await
                        })
                    });
                if tx.send(result).is_ok() {
                    ctx.request_repaint();
                }
            });
        Self { rx, _cancel: stop }
    }

    pub fn poll(slot: &mut Option<Self>) -> Option<Result<T>> {
        let result = match slot.as_ref()?.rx.try_recv() {
            Err(mpsc::TryRecvError::Empty) => return None,
            Err(_) => Err(STOPPED),
            Ok(result) => result,
        };
        *slot = None;
        Some(result)
    }
}

pub(super) fn client() -> Result<Client> {
    builder().build().map_err(|_| TRANSPORT)
}

pub(super) fn builder() -> reqwest::ClientBuilder {
    Client::builder()
        .no_proxy()
        .retry(reqwest::retry::never())
        .https_only(true)
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(6))
        .timeout(Duration::from_secs(12))
        .http1_only()
}

pub(super) async fn send(request: RequestBuilder) -> Result<Response> {
    request
        .header(header::CACHE_CONTROL, "no-store")
        .header(header::ACCEPT_ENCODING, "identity")
        .send()
        .await
        .map_err(|_| TRANSPORT)
}

pub(super) async fn read<T: DeserializeOwned>(request: RequestBuilder, limit: usize) -> Result<T> {
    let mut response = send(request.header(header::ACCEPT, "application/json")).await?;
    match response.status().as_u16() {
        200 => (),
        401 | 403 => return Err(REVOKED),
        300..=399 => return Err("已拒绝重定向，请使用最终 HTTPS 地址"),
        404 | 405 => return Err("接口不可用，请核对服务器版本或套餐"),
        429 => return Err("查询过于频繁，请稍后再试"),
        _ => return Err("服务暂时不可用，请稍后再试"),
    }
    if response.content_length().is_some_and(|n| n > limit as u64) {
        return Err(INVALID);
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| TRANSPORT)? {
        if bytes.len() + chunk.len() > limit {
            return Err(INVALID);
        }
        bytes.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&bytes).map_err(|_| INVALID)
}

pub(super) fn https(raw: &str) -> Option<Url> {
    if raw.len() > 3000
        || !raw.get(..8)?.eq_ignore_ascii_case("https://")
        || raw
            .chars()
            .any(|c| c.is_control() || c.is_whitespace() || "\\#\"".contains(c))
    {
        return None;
    }
    let host = raw[8..].split(['/', '?']).next()?;
    if host.is_empty() || host.contains(['@', '%']) || host.ends_with(':') {
        return None;
    }
    let parsed = Url::parse(raw).ok()?;
    (parsed.scheme() == "https"
        && parsed.host().is_some()
        && parsed.port() != Some(0)
        && parsed.username().is_empty()
        && parsed.password().is_none()
        && parsed.fragment().is_none()
        && !parsed.path().starts_with("//")
        && parsed.as_str().len() <= 3000)
        .then_some(parsed)
}
