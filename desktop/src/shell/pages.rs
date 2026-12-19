use crate::{
    pages::*,
    shared::{Context, Store},
};

#[derive(Copy, Clone, Debug, Eq, PartialEq, Hash, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub(super) enum Page {
    Home,
    Library,
    Settings,
    Books,
    Music,
    Feeds,
    Interests,
    Blog,
    Ledger,
    Devices,
    Ai,
    Nodes,
    Tools,
    Sync,
}
use Page::*;

pub(super) const MODULES: [Page; 11] = [
    Books, Music, Feeds, Interests, Blog, Ledger, Devices, Ai, Nodes, Tools, Sync,
];
pub(super) const DEFAULT_DOCK: [Page; 3] = [Books, Library, Music];

impl Page {
    pub fn all() -> impl Iterator<Item = Self> {
        [Home, Library, Settings].into_iter().chain(MODULES)
    }
    pub fn parse(id: &str) -> Option<Self> {
        Self::all().find(|p| p.id() == id)
    }

    fn info(self) -> (&'static str, &'static str, &'static str, &'static str) {
        match self {
            Home => ("home", "工作台", "查看近况与常用内容", "首页 概览 继续"),
            Library => (
                "library",
                "收藏馆",
                "浏览全部已开启的功能",
                "模块 全部 导航",
            ),
            Settings => (
                "settings",
                "设置",
                "外观、模块与登录启动",
                "偏好 字号 主题 开机 自启 快捷键 入口 小组件",
            ),
            Books => (
                "books",
                "书房",
                "打开书架，继续阅读",
                "阅读 小说 书源 电子书 漫画 笔记 txt epub",
            ),
            Music => (
                "music",
                "音乐",
                "本地曲库、歌单与播放",
                "网易云 飞牛 歌词 播放器 本机 歌曲 nas",
            ),
            Feeds => (
                "feeds",
                "RSS 阅读",
                "文章、星标与订阅维护",
                "订阅源 新闻 博文 未读 视频 freshrss 维护",
            ),
            Interests => (
                "interests",
                "兴趣馆",
                "收藏、项目与时间线",
                "收藏夹 导入 回顾 github b站 哔哩哔哩",
            ),
            Blog => (
                "blog",
                "博客工作室",
                "撰写文章，整理草稿",
                "写作 编辑 发布 studio",
            ),
            Ledger => (
                "ledger",
                "蜜蜂记账",
                "记一笔，查看收支",
                "账本 收入 支出 记帐 beecount",
            ),
            Devices => (
                "devices",
                "设备监控",
                "本机负载与只读监控",
                "服务器 主机 手机 配对 连接 mac cpu 内存",
            ),
            Ai => ("ai", "AI 订阅", "查看额度与用量", "余额 codex 用量 模型"),
            Nodes => (
                "nodes",
                "节点管理",
                "订阅流量与到期时间",
                "流量 自有节点 订阅",
            ),
            Tools => (
                "tools",
                "电脑工具",
                "连接 Windows 电脑助手",
                "配对 快捷操作 rustdesk bettbox pc1 tailscale",
            ),
            Sync => (
                "sync",
                "同步",
                "管理设备与同步范围",
                "云端 授权 配对 局域网 同步设置",
            ),
        }
    }
    pub fn id(self) -> &'static str {
        self.info().0
    }
    pub fn title(self) -> &'static str {
        self.info().1
    }
    pub fn hint(self) -> &'static str {
        self.info().2
    }
    pub fn section(self) -> &'static str {
        match self {
            Self::Books | Self::Music | Self::Feeds => "阅读与音乐",
            Self::Blog | Self::Interests | Self::Ledger => "创作与记录",
            Self::Ai | Self::Devices | Self::Nodes | Self::Tools | Self::Sync => "设备与服务",
            _ => "Litz",
        }
    }
    pub fn matches(self, text: &str) -> bool {
        let (id, title, hint, terms) = self.info();
        let haystack = format!("{id} {title} {hint} {terms}").to_lowercase();
        text.split_whitespace()
            .all(|w| haystack.contains(&w.to_lowercase()))
    }
    pub fn is_module(self) -> bool {
        MODULES.contains(&self)
    }

    pub fn summary(self, store: &Store) -> Option<(String, String)> {
        if !self.is_module() || self == Ledger || !store.enabled(self.id()) {
            return None;
        }
        store
            .get_summary(self.id())
            .filter(|(title, _)| !title.trim().is_empty())
    }
}

// Keep each module's concrete type and lifecycle independent. In particular
// the ledger must release its encrypted session when the user leaves it.
macro_rules! page_slots {
    ($($field:ident: $kind:ty => $route:ident),+ $(,)?) => {
        #[derive(Default)]
        pub(super) struct Sessions { $( pub $field:Option<Box<$kind>>, )+ }
        impl Sessions {
            pub fn prepare(&mut self,ctx:&egui::Context,cx:&mut Context<'_>,current:Page) {
                $(
                    if cx.store.enabled($route.id()) && ($route!=Ledger || current==Ledger) {
                        self.$field.get_or_insert_with(Box::default).tick(ctx,cx);
                    } else if let Some(mut page)=self.$field.take() { page.deactivate(cx); }
                )+
            }
            pub fn ui(&mut self,page:Page,ui:&mut egui::Ui,cx:&mut Context<'_>) {
                match page {
                    $($route=>if let Some(state)=self.$field.as_mut(){state.ui(ui,cx);},)+
                    _=>{}
                }
            }
            pub fn back(&mut self,page:Page)->bool {
                match page {
                    $($route=>self.$field.as_mut().is_some_and(|state|state.back()),)+
                    _=>false,
                }
            }
            pub fn stop(&mut self,page:Page,store:&mut Store) -> Option<String> {
                let mut cx = Context { store, navigate:None, notice:None, query:"" };
                match page {
                    $($route=>if let Some(mut live)=self.$field.take() { live.deactivate(&mut cx); },)+
                    _=>{}
                }
                cx.notice
            }
        }
    };
}

page_slots! {
    books: books::Books => Books,
    music: music::Music => Music,
    feeds: feeds::Feeds => Feeds,
    interests: interests::Interests => Interests,
    blog: blog::Blog => Blog,
    ledger: ledger::Ledger => Ledger,
    devices: devices::Devices => Devices,
    ai: devices::Ai => Ai,
    nodes: devices::Nodes => Nodes,
    tools: tools::Tools => Tools,
    sync: sync::SyncPage => Sync,
}
