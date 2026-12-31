//! Each visible attempt owns independent channels. The worker holds the
//! session secret and has no Store. Only the UI can request the next poll.
use super::{wire, Result};
use crate::pages::devices::net;
use qrcode::QrCode;
use std::{
    sync::mpsc,
    time::{Duration, Instant},
};
use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver, UnboundedSender};

const STOPPED: &str = "扫码已停止，请重新申请";
const POLL_INTERVAL: Duration = Duration::from_millis(2500);
const VERIFY: &str = "核对时间已过，请先在手机确认授权状态";

pub(super) struct Card {
    pub code: QrCode,
    pub check: String,
    pub end: Instant,
    pub scanned: bool,
}

pub(super) enum Event {
    Show(Card),
    Waiting(bool, Instant),
    Approved(wire::Receipt, Instant),
    Denied,
    Expired,
    Timeout,
    Cancelled,
}

enum Command {
    Poll,
    Cancel,
}

pub(super) struct Session {
    pub origin: String,
    pub card: Option<Card>,
    pub replacing: bool,
    commands: UnboundedSender<Command>,
    events: mpsc::Receiver<Result<Event>>,
    polling: bool,
    interrupted: bool,
    due: Instant,
}

impl Session {
    pub fn start(ctx: &egui::Context, origin: String) -> Result<Self> {
        let (send, events) = mpsc::channel();
        let (commands, receive) = unbounded_channel();
        let endpoint = origin.clone();
        let ctx = ctx.clone();
        std::thread::Builder::new()
            .name("litz-device".into())
            .spawn(move || {
                let emit = |event| {
                    let accepted = send.send(event).is_ok();
                    if accepted {
                        ctx.request_repaint();
                    }
                    accepted
                };
                let result = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(|_| STOPPED)
                    .and_then(|rt| rt.block_on(run(&endpoint, receive, &emit)));
                emit(result);
            })
            .map_err(|_| STOPPED)?;
        Ok(Self {
            origin,
            commands,
            events,
            card: None,
            replacing: false,
            polling: false,
            interrupted: false,
            due: Instant::now() + POLL_INTERVAL,
        })
    }

    // Never reuse the old receiver for the next QR. Ignore an in-flight
    // approval even if it was queued just before the user pressed Replace.
    pub fn replace(&mut self) {
        self.replacing = true;
        self.card = None;
        let _ = self.commands.send(Command::Cancel);
    }

    pub fn pause(&mut self) {
        self.interrupted |= self.polling;
    }

    pub fn advance(&mut self, now: Instant) -> Result<Option<Event>> {
        use mpsc::TryRecvError;
        let event = match self.events.try_recv() {
            Ok(reply) => Some(reply?),
            Err(TryRecvError::Empty) => None,
            Err(TryRecvError::Disconnected) => return Err(STOPPED),
        };
        if self.replacing {
            return match event {
                Some(Event::Cancelled | Event::Expired) => Ok(Some(Event::Cancelled)),
                Some(Event::Approved(..)) => Err("此码已处理，请在手机核对授权后重试"),
                Some(Event::Denied) => Ok(Some(Event::Denied)),
                Some(Event::Timeout) => Err(VERIFY),
                _ => Ok(None),
            };
        }
        match event {
            Some(Event::Show(card)) => {
                self.card = Some(card);
                self.due = now + POLL_INTERVAL;
            }
            Some(Event::Waiting(scanned, end)) => {
                let card = self.card.as_mut().ok_or(STOPPED)?;
                card.scanned |= scanned;
                card.end = card.end.min(end);
                self.polling = false;
                self.due = now + POLL_INTERVAL;
            }
            // The server can issue only before expiry. A response to an
            // already-sent poll may arrive just after the local countdown.
            Some(Event::Approved(_, received))
                if !self.polling
                    || self.interrupted
                    || now.saturating_duration_since(received) > POLL_INTERVAL =>
            {
                return Err("连接窗口已变化，请在手机核对已授权设备");
            }
            Some(Event::Timeout) => {
                return if self.card.as_ref().is_some_and(|card| card.scanned) {
                    Err(VERIFY)
                } else {
                    Ok(Some(Event::Expired))
                };
            }
            Some(done) => return Ok(Some(done)),
            None => {}
        }
        if let Some(card) = &self.card {
            // Poll can consume a one-shot receipt. Never probe after expiry.
            if !self.polling && now >= card.end {
                return if card.scanned {
                    Err(VERIFY)
                } else {
                    Ok(Some(Event::Expired))
                };
            }
            if !self.polling && now >= self.due {
                self.commands.send(Command::Poll).map_err(|_| STOPPED)?;
                self.polling = true;
                self.interrupted = false;
            }
        }
        Ok(None)
    }
}

async fn run(
    origin: &str,
    mut commands: UnboundedReceiver<Command>,
    emit: &impl Fn(Result<Event>) -> bool,
) -> Result<Event> {
    if commands.is_closed() {
        return Err(STOPPED);
    }
    let client = net::client()?;
    let start = Instant::now();
    let ticket = wire::create(&client, origin).await?;
    let mut end = start + Duration::from_secs(u64::from(wire::MAX_TTL));
    // If the UI left while creation was in flight, still cancel the returned ticket.
    let cancel = || async {
        ticket.cancel(&client, origin).await?;
        Ok(Event::Cancelled)
    };
    let Ok(code) = QrCode::new(ticket.payload().as_bytes()) else {
        let _ = cancel().await;
        return Err(STOPPED);
    };
    if commands.is_closed()
        || !emit(Ok(Event::Show(Card {
            code,
            check: ticket.check.clone(),
            end,
            scanned: false,
        })))
    {
        return cancel().await;
    }
    loop {
        let command = tokio::select! {
            biased;
            message = commands.recv() => message,
            _ = tokio::time::sleep_until(end.into()) => return Ok(Event::Timeout),
        };
        if !matches!(command, Some(Command::Poll)) {
            return cancel().await;
        }
        let sent = Instant::now();
        if sent >= end {
            return Ok(Event::Timeout);
        }
        let reply = tokio::select! {
            biased;
            _ = commands.recv() => return cancel().await,
            response = ticket.poll(&client, origin) => response,
        };
        let (scanned, ttl) = match reply {
            Ok(wire::Poll::Pending { ttl, .. }) => (false, ttl),
            Ok(wire::Poll::Scanned { ttl, .. }) => (true, ttl),
            Ok(wire::Poll::Expired { .. }) => return Ok(Event::Expired),
            Ok(wire::Poll::Denied { .. }) => return Ok(Event::Denied),
            Ok(wire::Poll::Approved { receipt, .. }) => {
                return Ok(Event::Approved(receipt, Instant::now()))
            }
            Err(message) => {
                emit(Err(message));
                return cancel().await;
            }
        };
        end = end.min(sent + Duration::from_secs(u64::from(ttl)));
        if !emit(Ok(Event::Waiting(scanned, end))) {
            return cancel().await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    type Harness = (
        Session,
        mpsc::Sender<Result<Event>>,
        UnboundedReceiver<Command>,
    );

    fn fixture(now: Instant, scanned: bool) -> Harness {
        let (send, events) = mpsc::channel();
        let (commands, receive) = unbounded_channel();
        let session = Session {
            origin: "https://desktop.example.invalid".into(),
            commands,
            events,
            replacing: false,
            polling: false,
            interrupted: false,
            due: now + POLL_INTERVAL,
            card: Some(Card {
                code: QrCode::new(format!("litz-device:1:{}", "a".repeat(32)).as_bytes()).unwrap(),
                check: "000123".into(),
                end: now + Duration::from_secs(10),
                scanned,
            }),
        };
        (session, send, receive)
    }

    fn approved(at: Instant) -> Event {
        Event::Approved(
            serde_json::from_value(json!({
                "v":2, "device":"2".repeat(16), "token":"Q".repeat(43), "grants":["monitor"],
            }))
            .unwrap(),
            at,
        )
    }

    #[test]
    fn no_probe_after_expiry_but_an_already_sent_visible_poll_can_finish() {
        let now = Instant::now();
        let end = now + Duration::from_secs(10);
        let (mut waiting, _send, mut receive) = fixture(now, false);
        assert!(matches!(waiting.advance(end), Ok(Some(Event::Expired))));
        assert!(receive.try_recv().is_err());
        let (mut scanned, _send, mut receive) = fixture(now, true);
        assert!(scanned.advance(end).is_err());
        assert!(receive.try_recv().is_err());
        let (mut active, send, mut receive) = fixture(now, true);
        assert!(matches!(active.advance(now), Ok(None)));
        assert!(receive.try_recv().is_err());
        assert!(matches!(active.advance(now + POLL_INTERVAL), Ok(None)));
        assert!(matches!(receive.try_recv(), Ok(Command::Poll)));
        assert!(matches!(active.advance(end), Ok(None)));
        assert!(receive.try_recv().is_err());
        assert!(send.send(Ok(approved(end))).is_ok());
        assert!(matches!(active.advance(end), Ok(Some(Event::Approved(..)))));
    }

    #[test]
    fn manual_rotation_waits_for_cancellation_and_drops_late_approval() {
        let now = Instant::now();
        let (mut scan, send, mut receive) = fixture(now, true);
        scan.replace();
        assert!(scan.card.is_none());
        assert!(matches!(receive.try_recv(), Ok(Command::Cancel)));
        assert!(matches!(scan.advance(now), Ok(None)));
        assert!(send.send(Ok(Event::Cancelled)).is_ok());
        assert!(matches!(scan.advance(now), Ok(Some(Event::Cancelled))));
        for replace in [true, false] {
            let (mut active, send, mut receive) = fixture(now, true);
            let at = now + POLL_INTERVAL;
            assert!(matches!(active.advance(at), Ok(None)));
            assert!(matches!(receive.try_recv(), Ok(Command::Poll)));
            if replace {
                active.replace();
            } else {
                active.pause();
            }
            assert!(send.send(Ok(approved(at))).is_ok());
            assert!(active.advance(at).is_err());
            drop(active);
            assert!(receive.is_closed());
            assert!(send.send(Ok(approved(at))).is_err());
        }
    }

    #[test]
    fn only_confirmed_expiry_renews_a_scanned_session() {
        let now = Instant::now();
        let (mut active, send, _receive) = fixture(now, true);
        assert!(send.send(Ok(Event::Denied)).is_ok());
        assert!(matches!(active.advance(now), Ok(Some(Event::Denied))));
        assert!(send.send(Ok(Event::Timeout)).is_ok());
        assert!(active.advance(now).is_err());
        assert!(send.send(Ok(Event::Expired)).is_ok());
        assert!(matches!(active.advance(now), Ok(Some(Event::Expired))));
        active.replace();
        assert!(send.send(Ok(Event::Timeout)).is_ok());
        assert!(active.advance(now).is_err());
    }
}
