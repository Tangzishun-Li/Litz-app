//! Ephemeral receipts for the active player and the last committed offline copy.
//! Workers hold weak references so a previous occurrence can never update a new one.
use std::sync::{Arc, Mutex, Weak};
use std::time::{Duration, Instant};

#[derive(Clone, Copy)]
pub enum Kind {
    Audio,
    Cover,
    Save,
}

pub fn valid(id: &str) -> bool {
    (1..=32).contains(&id.len())
        && id.as_bytes()[0].is_ascii_lowercase()
        && id
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'-' | b'_'))
}

pub fn header(headers: &reqwest::header::HeaderMap, cover: bool) -> Option<String> {
    let name = if cover {
        "x-litz-cover-route"
    } else {
        "x-litz-route"
    };
    let all = headers.get_all(name);
    let mut values = all.iter();
    let id = values.next()?.to_str().ok()?;
    (values.next().is_none() && valid(id) && !(cover && id == "fallback")).then(|| id.to_owned())
}

type Receipt = Mutex<Option<(String, Instant)>>;
static ACCESS: Mutex<Option<Access>> = Mutex::new(None);

// Each live NAS authorization owns a fresh generation. No token or origin
// travels with the media worker, and finishing a job cannot start a session.
#[derive(Default)]
struct Access {
    generation: Arc<()>,
    playing: Weak<Proof>,
    saved: Weak<Proof>,
}

impl Access {
    fn start(&mut self, track: Option<&str>) -> Arc<Proof> {
        let proof = Arc::new(Proof {
            generation: Arc::downgrade(&self.generation),
            track: track.unwrap_or_default().into(),
            ..Default::default()
        });
        if track.is_some() {
            self.playing = Arc::downgrade(&proof);
        } else {
            self.saved = Arc::downgrade(&proof);
        }
        proof
    }
}

pub fn authorize() {
    if let Ok(mut access) = ACCESS.lock() {
        *access = Some(Access::default());
    }
}

#[derive(Default)]
pub struct Proof {
    generation: Weak<()>,
    track: String,
    audio: Receipt,
    cover: Receipt,
}
impl Proof {
    fn start(track: Option<&str>) -> Arc<Self> {
        ACCESS
            .lock()
            .ok()
            .and_then(|mut state| state.as_mut().map(|access| access.start(track)))
            .unwrap_or_default()
    }

    pub fn playing(track: &str) -> Arc<Self> {
        Self::start(Some(track))
    }

    pub fn saving() -> Arc<Self> {
        Self::start(None)
    }

    pub fn for_cover(track: &str) -> Option<Weak<Self>> {
        let owner = ACCESS.lock().ok()?.as_ref()?.playing.upgrade()?;
        (owner.track == track).then(|| Arc::downgrade(&owner))
    }

    fn slot(&self, kind: Kind) -> &Receipt {
        match kind {
            Kind::Cover => &self.cover,
            Kind::Audio | Kind::Save => &self.audio,
        }
    }

    pub fn record(&self, kind: Kind, id: Option<String>) {
        if self.generation.upgrade().is_none() {
            return;
        }
        if let Ok(mut slot) = self.slot(kind).lock() {
            *slot = id.filter(|v| valid(v)).map(|v| (v, Instant::now()));
        }
    }
}

pub fn invalidate() {
    if let Ok(mut access) = ACCESS.lock() {
        *access = None;
    }
}

pub fn actual(kind: Kind) -> Option<String> {
    let state = ACCESS.lock().ok()?;
    let access = state.as_ref()?;
    let owner = if matches!(kind, Kind::Save) {
        access.saved.upgrade()?
    } else {
        access.playing.upgrade()?
    };
    let receipt = owner.slot(kind).lock().ok()?;
    let (name, at) = receipt.as_ref()?;
    (at.elapsed() <= Duration::from_secs(90)).then(|| name.clone())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn late_media_and_offline_commit_cannot_publish_to_a_new_binding() {
        let mut first = Access::default();
        let song = first.start(Some("same"));
        let save = first.start(None);
        drop(first);
        let mut second = Access::default();
        let current = second.start(Some("same"));
        let saved = second.start(None);
        current.record(Kind::Audio, Some("east".into()));
        saved.record(Kind::Save, Some("east".into()));
        song.record(Kind::Audio, Some("north".into()));
        song.record(Kind::Cover, Some("north".into()));
        save.record(Kind::Save, Some("north".into()));
        assert!(song.audio.lock().unwrap().is_none());
        assert!(song.cover.lock().unwrap().is_none());
        assert!(save.audio.lock().unwrap().is_none());
        for item in [second.playing, second.saved] {
            let owner = item.upgrade().unwrap();
            assert_eq!(owner.audio.lock().unwrap().as_ref().unwrap().0, "east");
        }
    }

    #[test]
    fn concurrent_cover_and_old_song_do_not_supply_the_audio_route() {
        let old = Arc::new(Proof::default());
        let late = Arc::downgrade(&old);
        drop(old);
        let mut access = Access::default();
        let current = access.start(Some("current"));
        let mut fields = reqwest::header::HeaderMap::new();
        fields.insert("x-litz-cover-route", "east".parse().unwrap());
        current.record(Kind::Cover, header(&fields, true));
        assert!(current.audio.lock().unwrap().is_none());
        assert!(late.upgrade().is_none());
        fields.insert("x-litz-route", "north".parse().unwrap());
        current.record(Kind::Audio, header(&fields, false));
        assert_eq!(current.audio.lock().unwrap().as_ref().unwrap().0, "north");
        assert_eq!(current.cover.lock().unwrap().as_ref().unwrap().0, "east");
        fields.append("x-litz-route", "north".parse().unwrap());
        assert!(header(&fields, false).is_none());
        fields.insert("x-litz-route", "east/path".parse().unwrap());
        assert!(header(&fields, false).is_none());
    }
}
