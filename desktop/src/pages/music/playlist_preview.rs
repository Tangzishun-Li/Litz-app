//! Synthetic metadata for the packaged --smoke screenshots. Never load an
//! audio file, cover URL, server profile or online playback credential.
use super::{
    netease_cloud::{CloudEntry, CloudOpen},
    *,
};

impl Music {
    pub(crate) fn seed_playlist_preview(&mut self, store: &Store, detail: bool) -> bool {
        if !store.is_preview() {
            return false;
        }
        self.restore(store);
        self.go(Tab::Cloud);
        if self.cloud.entries.is_empty() {
            self.cloud.entries = [
                ("我喜欢的音乐", 126),
                ("晴日漂流", 8),
                ("夜车驶过山谷", 24),
                ("午后唱片店", 17),
                ("一切从清晨开始", 36),
                ("林间散步", 7),
                ("海岸线以北", 32),
                ("看云的人", 21),
                ("无人站台", 14),
                ("城市与微光", 11),
            ]
            .into_iter()
            .enumerate()
            .map(|(i, (name, count))| CloudEntry {
                key: format!("preview-{i}"),
                name: name.into(),
                count,
            })
            .collect();
        }
        if !detail {
            self.cloud.open = None;
            self.matched = None;
            return true;
        }
        if self.cloud.open.is_some() {
            return true;
        }
        let rows = [
            ("出发前的蓝色", "枫叶站", "晚风来信", 214),
            ("光落在站台", "半岛候鸟", "乘车指南", 187),
            ("玻璃窗的倒影", "风塔", "灯塔的背面", 239),
            ("远山慢慢", "向北行", "窗外有雨", 281),
            ("十七公里的潮声", "木屿", "浪花手记", 245),
            ("日光放映室", "晚橙", "晴天备忘", 195),
            ("听海岸回信", "镜海", "小镇的夏天", 208),
            ("漫游终点", "枫叶站", "晚风来信", 231),
        ]
        .map(|(title, artist, album, seconds)| {
            serde_json::json!({
                "name":title,"ar":[{"name":artist}],"al":{"name":album},"dt":seconds*1000
            })
        });
        let Some(entry) = self.cloud.entries.get(1) else {
            return false;
        };
        let Ok(snapshot) = Snapshot::netease_cloud(&entry.name, &rows, 1) else {
            return false;
        };
        // An in-memory index allows the normal matcher to distinguish playable
        // rows from missing ones. There is no profile to fetch artwork with.
        let account = "preview".to_owned();
        self.db.nas_account = Some(account.clone());
        for (i, song) in snapshot.songs.iter().enumerate().filter(|(i, _)| *i != 2) {
            let id = format!("sample-{i}");
            self.db.tracks.insert(
                id.clone(),
                Track {
                    id: id.clone(),
                    title: song.title.clone(),
                    artist: song.artist.clone(),
                    album: song.album.clone(),
                    duration: song.seconds * 1000,
                    source: Source::Nas {
                        account: account.clone(),
                        song: id,
                        cover: String::new(),
                        album_art: String::new(),
                    },
                },
            );
        }
        self.cloud.open = Some(CloudOpen {
            key: entry.key.clone(),
            snapshot,
            songs: Default::default(),
        });
        self.matched = None;
        true
    }
}
