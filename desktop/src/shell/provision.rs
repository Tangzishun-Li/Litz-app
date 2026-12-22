use super::{Page, Shell};
use crate::setup::Bundle;
use std::path::PathBuf;
use zeroize::Zeroizing;

#[derive(Default)]
pub(super) struct Import {
    file: Option<PathBuf>,
    code: Zeroizing<String>,
    preview: Option<Bundle>,
    sync: bool,
    pub(super) message: String,
}

impl Shell {
    pub(super) fn setup_ui(&mut self, ui: &mut egui::Ui) {
        if self.store.is_preview() {
            ui.weak("合成预览不会导入连接。");
            return;
        }
        let state = &mut self.settings.setup;
        if !state.message.is_empty() {
            ui.label(&state.message);
        }
        let mut go = false;
        if let Some(b) = &state.preview {
            ui.strong("请核对四个服务地址");
            for (title, site) in b.sites() {
                ui.horizontal_wrapped(|ui| {
                    ui.label(title);
                    ui.monospace(site);
                });
            }
            ui.label("导入后查询监控、最新文章和飞牛歌曲。每次启动只读查询监控，可在设备页关闭。已有连接会保留并中止整次导入。");
            ui.checkbox(&mut state.sync, "在此电脑开启全部可用的同步类别");
            if state.sync {
                ui.weak("包括书架和进度、歌单、历史、队列、喜欢、RSS 已读与星标、兴趣馆公开收藏。也会同步本机的变更与删除。");
            }
            ui.horizontal_wrapped(|ui| {
                go = ui.button("确认导入并连接").clicked();
                if ui.button("取消导入").clicked() {
                    *state = Import::default();
                }
            });
        } else {
            ui.weak("选择为此电脑生成的 .litz 文件。导入码请从授权设备单独获取。");
            if ui.button("选择加密连接文件").clicked() {
                if let Some(file) = rfd::FileDialog::new()
                    .add_filter("Litz", &["litz"])
                    .pick_file()
                {
                    *state = Import {
                        file: Some(file),
                        ..Default::default()
                    };
                }
            }
            if let Some(p) = &state.file {
                ui.label("已选文件");
                ui.horizontal_wrapped(|ui| {
                    ui.add(
                        egui::TextEdit::singleline(&mut *state.code)
                            .hint_text("24 位导入码")
                            .password(true)
                            .char_limit(35),
                    );
                    if ui.button("查看连接").clicked() {
                        match Bundle::open(p, &state.code) {
                            Ok(b) => {
                                state.preview = Some(b);
                                state.message.clear();
                            }
                            Err(e) => state.message = e,
                        }
                        state.code = Default::default();
                    }
                });
            }
        }
        if !go {
            return;
        }
        let (Some(b), running) = (state.preview.take(), state.sync) else {
            return;
        };
        let result = (|| {
            self.store.trial(|draft| b.install(draft, running))?;
            if self.sessions.devices.as_ref().is_some_and(|d| d.pairing())
                || self.sessions.sync.as_ref().is_some_and(|s| s.busy())
            {
                return Err("请先完成配对或退出局域网互传，再导入连接".into());
            }
            for page in [Page::Sync, Page::Music, Page::Feeds, Page::Devices] {
                if let Some(msg) = self.sessions.stop(page, &mut self.store) {
                    return Err(msg);
                }
            }
            self.store.flush()?;
            b.install(&mut self.store, running)
        })();
        self.settings.setup = Import::default();
        match result {
            Ok(()) => {
                self.go(Page::Home);
                self.notify("已保存四项连接，正在获取服务器内容");
            }
            Err(msg) => self.settings.setup.message = msg,
        }
    }
}
