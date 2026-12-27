//! Only the selected stream may write to the decoder. Both HTTP clients use
//! their usual independent credentials, response validation and size bounds.
use super::super::{
    delivery::{Kind, Proof},
    online::Request,
    work::CANCELLED,
};
use super::*;
use std::cell::Cell;
use std::sync::{atomic::Ordering::AcqRel, OnceLock};

const HEAD: usize = 4096;
const UNAVAILABLE: &str = "网易云和飞牛中转均未返回可用音频";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(in crate::pages::music) enum Lane {
    Cloud,
    Relay,
}

impl Lane {
    fn other(self) -> Self {
        match self {
            Self::Cloud => Self::Relay,
            Self::Relay => Self::Cloud,
        }
    }
    pub(in crate::pages::music) fn label(self) -> &'static str {
        match self {
            Self::Cloud => "网易云在线",
            Self::Relay => "飞牛中转",
        }
    }
}

enum Stream {
    Cloud(Request),
    Relay(Track, Profile),
}

#[derive(Default)]
pub(super) struct Race {
    stops: [Stop; 2],
    failed: AtomicU32,
    winner: OnceLock<Lane>,
}

impl Race {
    pub(super) fn winner(&self) -> Option<Lane> {
        self.winner.get().copied()
    }

    pub(super) fn alternate(&self) -> Option<Lane> {
        let other = self.winner()?.other();
        (self.failed.load(Acquire) & (1 << other as usize) == 0).then_some(other)
    }

    pub(super) fn cancel(&self) {
        for stop in &self.stops {
            stop.cancel();
        }
    }

    // The route header is delivered after the first chunk. A short first
    // chunk may not have won yet. Keep it local until the relay actually wins.
    fn delivered(&self, route: &Cell<Option<String>>) -> Option<String> {
        if self.winner() == Some(Lane::Relay) && self.stops[Lane::Relay as usize].check().is_ok() {
            route.take()
        } else {
            None
        }
    }

    pub(super) fn start(
        self: &Arc<Self>,
        track: Track,
        profile: Profile,
        request: Request,
        buffer: &Arc<BufferSlot>,
        current: std::sync::Weak<Proof>,
    ) {
        for (lane, stream) in [
            (Lane::Relay, Stream::Relay(track, profile)),
            (Lane::Cloud, Stream::Cloud(request)),
        ] {
            let race = self.clone();
            let current = current.clone();
            let feed = buffer.clone();
            let task = thread::Builder::new()
                .name("music-first-audio".into())
                .spawn(move || {
                    let stop = &race.stops[lane as usize];
                    let mut prefix = Vec::with_capacity(HEAD);
                    let route = Cell::new(None);
                    let publish = || {
                        if let Some(id) = race.delivered(&route) {
                            if let Some(owner) = current.upgrade() {
                                owner.record(Kind::Audio, Some(id));
                            }
                        }
                    };
                    let status = match stream {
                        Stream::Cloud(req) => req.stream(stop, |part, total| {
                            race.append(lane, &feed, &mut prefix, part, total)
                        }),
                        Stream::Relay(t, profile) => profile.stream(
                            &t,
                            stop,
                            |part, total| {
                                race.append(lane, &feed, &mut prefix, part, total)?;
                                publish();
                                Ok(())
                            },
                            |id| {
                                route.set(id);
                                publish();
                            },
                        ),
                    }
                    .and_then(|()| race.complete(lane, &feed, &mut prefix));
                    if lane == Lane::Relay && status.is_ok() {
                        // A short chunked stream may only have won at EOF.
                        publish();
                    }
                    race.finish(lane, &feed, status);
                });
            if task.is_err() {
                self.finish(lane, buffer, Err(NET));
            }
        }
    }

    // Both clients verify any declared length before reporting a clean EOF.
    // With no Content-Length a small valid recording may never fill HEAD.
    fn complete(&self, lane: Lane, feed: &BufferSlot, prefix: &mut Vec<u8>) -> Outcome<()> {
        self.stops[lane as usize].check()?;
        if let Some(winner) = self.winner() {
            return if winner == lane {
                Ok(())
            } else {
                Err(CANCELLED)
            };
        }
        // At EOF we have the entire candidate. Do not cancel the other lane
        // for an empty response, metadata alone or an undecodable file.
        if prefix.len() >= HEAD
            || !audio_header(prefix)
            || Decoder::new(io::Cursor::new(prefix.clone()))
                .ok()
                .and_then(|mut decoder| decoder.next())
                .is_none()
        {
            return Err(BAD_FILE);
        }
        let size = prefix.len() as u64;
        self.append(lane, feed, prefix, &[], Some(size))
    }

    fn append(
        &self,
        lane: Lane,
        feed: &BufferSlot,
        prefix: &mut Vec<u8>,
        part: &[u8],
        total: Option<u64>,
    ) -> Outcome<()> {
        self.stops[lane as usize].check()?;
        if let Some(first) = self.winner() {
            return if first == lane {
                feed.extend(part, total)
            } else {
                Err(CANCELLED)
            };
        }
        let target = total.unwrap_or(HEAD as u64).min(HEAD as u64) as usize;
        let take = target.saturating_sub(prefix.len()).min(part.len());
        prefix.extend_from_slice(&part[..take]);
        if prefix.len() < target {
            return Ok(());
        }
        if !audio_header(prefix) {
            return Err(BAD_FILE);
        }
        self.winner.set(lane).map_err(|_| CANCELLED)?;
        self.stops[lane.other() as usize].cancel();
        feed.extend(prefix, total)?;
        feed.extend(&part[take..], total)
    }

    fn finish(&self, lane: Lane, feed: &BufferSlot, result: Outcome<()>) {
        if self.winner() == Some(lane) {
            feed.finish(result);
        } else if result != Err(CANCELLED) {
            // An unrecognized or failed response cannot win. A canceled
            // loser remains a candidate for one fresh playback attempt.
            let previous = self.failed.fetch_or(1 << lane as usize, AcqRel);
            if previous & (1 << lane.other() as usize) != 0 {
                feed.finish(Err(UNAVAILABLE));
            }
        }
    }
}

fn audio_header(data: &[u8]) -> bool {
    data.len() >= 12
        && (data.starts_with(b"ID3")
            || data.starts_with(b"fLaC")
            || data.starts_with(b"OggS")
            || (data.starts_with(b"RIFF") && &data[8..12] == b"WAVE")
            || (data.starts_with(b"FORM") && matches!(&data[8..12], b"AIFF" | b"AIFC"))
            || &data[4..8] == b"ftyp"
            || (data[0] == 0xff && data[1] & 0xe0 == 0xe0))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn short_wav() -> Vec<u8> {
        let mut bytes = super::super::super::files::sample_wav();
        bytes.truncate(44 + 1600);
        bytes[4..8].copy_from_slice(&1636_u32.to_le_bytes());
        bytes[40..44].copy_from_slice(&1600_u32.to_le_bytes());
        bytes
    }

    #[test]
    fn complete_short_chunked_audio_wins_once_and_only_relay_has_a_receipt() {
        let bytes = short_wav();
        for lane in [Lane::Relay, Lane::Cloud] {
            let race = Race::default();
            let feed = BufferSlot::default();
            let route = Cell::new(Some("north".to_owned()));
            let mut prefix = Vec::new();
            for chunk in bytes.chunks(117) {
                race.append(lane, &feed, &mut prefix, chunk, None).unwrap();
            }
            assert!(race.winner().is_none());
            assert!(race.delivered(&route).is_none());
            assert!(feed.state.lock().unwrap().bytes.is_empty());
            race.complete(lane, &feed, &mut prefix).unwrap();
            assert_eq!(race.winner(), Some(lane));
            assert_eq!(
                race.delivered(&route),
                (lane == Lane::Relay).then(|| "north".to_owned())
            );
            assert!(race.delivered(&route).is_none());
            let mut late = short_wav();
            assert_eq!(
                race.complete(lane.other(), &feed, &mut late),
                Err(CANCELLED)
            );
            race.finish(lane.other(), &feed, Err(CANCELLED));
            race.finish(lane, &feed, Ok(()));
            let state = feed.state.lock().unwrap();
            assert_eq!(state.bytes, bytes);
            assert_eq!(state.total, Some(bytes.len() as u64));
            assert_eq!(state.finished, Some(Ok(())));
        }
    }

    #[test]
    fn invalid_or_cancelled_short_streams_never_publish() {
        for mut prefix in [
            Vec::new(),
            b"RIFF0000WAVE".to_vec(),
            b"<html>error</html>".to_vec(),
        ] {
            let race = Race::default();
            let feed = BufferSlot::default();
            let route = Cell::new(Some("north".to_owned()));
            let result = race.complete(Lane::Relay, &feed, &mut prefix);
            assert_eq!(result, Err(BAD_FILE));
            race.finish(Lane::Relay, &feed, result);
            assert!(race.winner().is_none());
            assert!(race.stops[Lane::Cloud as usize].check().is_ok());
            assert!(race.delivered(&route).is_none());
            assert!(feed.state.lock().unwrap().bytes.is_empty());
        }
        let race = Race::default();
        let feed = BufferSlot::default();
        let route = Cell::new(Some("north".to_owned()));
        race.cancel();
        assert_eq!(
            race.complete(Lane::Relay, &feed, &mut short_wav()),
            Err(CANCELLED)
        );
        assert!(race.winner().is_none());
        assert!(race.delivered(&route).is_none());
        assert!(feed.state.lock().unwrap().bytes.is_empty());
    }

    #[test]
    fn racing_fallback_preserves_pause_and_cannot_report_a_late_receipt() {
        for first in [Lane::Cloud, Lane::Relay] {
            let race = Arc::new(Race::default());
            race.winner.set(first).unwrap();
            let ctrl = Arc::new(Control::new(0, 0.5, true));
            assert!(ctrl.race.set(race.clone()).is_ok());
            let (_tx, events) = mpsc::sync_channel(1);
            let player = Player {
                _proof: Arc::default(),
                ctrl,
                events,
            };
            assert_eq!(player.fallback(NET, false), Some((first.other(), true)));
            assert_eq!(player.fallback(OUTPUT, false), None);
            assert_eq!(player.fallback(CANCELLED, false), None);
            drop(player);
            let route = Cell::new(Some("north".to_owned()));
            assert!(race.delivered(&route).is_none());
        }
    }

    #[test]
    fn only_the_winning_relay_reports_delivery_even_with_a_split_prefix() {
        for lane in [Lane::Relay, Lane::Cloud] {
            let race = Race::default();
            let route = Cell::new(Some("north".to_owned()));
            assert_eq!(race.delivered(&route), None);
            race.winner.set(lane).unwrap();
            assert_eq!(
                race.delivered(&route),
                (lane == Lane::Relay).then(|| "north".to_owned())
            );
            assert_eq!(race.delivered(&route), None);
        }
    }

    #[test]
    fn only_the_first_usable_prefix_can_reach_the_decoder() {
        for first in [Lane::Relay, Lane::Cloud] {
            let race = Race::default();
            let feed = BufferSlot::default();
            let mut slow = Vec::new();
            let mut fast = Vec::new();
            let mut bytes = vec![0; HEAD + 12];
            bytes[..4].copy_from_slice(b"fLaC");
            race.append(first.other(), &feed, &mut slow, b"ID3", None)
                .unwrap();
            assert!(race.winner().is_none());
            race.append(first, &feed, &mut fast, &bytes, None).unwrap();
            assert_eq!(race.winner(), Some(first));
            assert!(race.stops[first.other() as usize].check().is_err());
            assert!(race
                .append(first.other(), &feed, &mut slow, &bytes, None)
                .is_err());
            race.finish(first.other(), &feed, Err(CANCELLED));
            assert_eq!(race.alternate(), Some(first.other()));
            race.append(first, &feed, &mut fast, &[1], None).unwrap();
            race.finish(first, &feed, Ok(()));
            bytes.push(1);
            let result = feed.state.lock().unwrap();
            assert_eq!(result.bytes, bytes);
            assert_eq!(result.finished, Some(Ok(())));
        }
    }

    #[test]
    fn errors_and_early_eof_do_not_win_or_trigger_another_failed_lane() {
        let race = Race::default();
        let feed = BufferSlot::default();
        let mut bad = Vec::new();
        assert!(race
            .append(
                Lane::Cloud,
                &feed,
                &mut bad,
                b"<html>error</html>",
                Some(18)
            )
            .is_err());
        race.finish(Lane::Cloud, &feed, Err(BAD_FILE));
        assert!(race.winner().is_none());
        race.append(
            Lane::Relay,
            &feed,
            &mut Vec::new(),
            b"RIFF0000WAVE",
            Some(12),
        )
        .unwrap();
        assert_eq!(race.winner(), Some(Lane::Relay));
        assert!(race.alternate().is_none());
        let race = Race::default();
        let feed = BufferSlot::default();
        race.finish(Lane::Cloud, &feed, Err(NET));
        race.finish(Lane::Relay, &feed, Ok(()));
        assert_eq!(feed.failure(), Some(UNAVAILABLE));
        assert!(feed.state.lock().unwrap().bytes.is_empty());
    }

    #[test]
    fn canceled_playback_accepts_no_late_prefix() {
        let race = Race::default();
        race.cancel();
        let feed = BufferSlot::default();
        for lane in [Lane::Cloud, Lane::Relay] {
            assert!(race
                .append(lane, &feed, &mut Vec::new(), b"RIFF0000WAVE", Some(12))
                .is_err());
        }
        assert!(race.winner().is_none());
    }
}
