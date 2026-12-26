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
static PLAYING: Mutex<Weak<Proof>> = Mutex::new(Weak::new());
static SAVED: Mutex<Weak<Proof>> = Mutex::new(Weak::new());

#[derive(Default)]
pub struct Proof {
    track: String,
    audio: Receipt,
    cover: Receipt,
}
impl Proof {
    pub fn playing(track: &str) -> Arc<Self> {
        let owner = Arc::new(Self {
            track: track.into(),
            ..Default::default()
        });
        if let Ok(mut current) = PLAYING.lock() {
            *current = Arc::downgrade(&owner);
        }
        owner
    }

    pub fn saved(route: Option<String>) -> Arc<Self> {
        let owner = Arc::new(Self::default());
        owner.record(Kind::Save, route);
        if let Ok(mut current) = SAVED.lock() {
            *current = Arc::downgrade(&owner);
        }
        owner
    }

    pub fn for_cover(track: &str) -> Option<Weak<Self>> {
        let owner = PLAYING.lock().ok()?.upgrade()?;
        (owner.track == track).then(|| Arc::downgrade(&owner))
    }

    fn slot(&self, kind: Kind) -> &Receipt {
        match kind {
            Kind::Cover => &self.cover,
            Kind::Audio | Kind::Save => &self.audio,
        }
    }

    pub fn record(&self, kind: Kind, id: Option<String>) {
        if let Ok(mut slot) = self.slot(kind).lock() {
            *slot = id.filter(|v| valid(v)).map(|v| (v, Instant::now()));
        }
    }
}

pub fn invalidate() {
    for slot in [&PLAYING, &SAVED] {
        if let Ok(mut current) = slot.lock() {
            *current = Weak::new();
        }
    }
}

pub fn actual(kind: Kind) -> Option<String> {
    let current = if matches!(kind, Kind::Save) {
        &SAVED
    } else {
        &PLAYING
    };
    let owner = current.lock().ok()?.upgrade()?;
    let receipt = owner.slot(kind).lock().ok()?;
    let (name, at) = receipt.as_ref()?;
    (at.elapsed() <= Duration::from_secs(90)).then(|| name.clone())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn concurrent_cover_and_old_song_do_not_supply_the_audio_route() {
        let old = Arc::new(Proof::default());
        let late = Arc::downgrade(&old);
        drop(old);
        let current = Proof::default();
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
