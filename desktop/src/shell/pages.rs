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
                "工具组",
                "浏览全部已开启的功能",
                "模块 全部 导航",
            ),
            Settings => (
                "settings",
                "设置",
                "外观、模块、设备与登录启动",
                "偏好 字号 主题 开机 自启 快捷键 入口 统一小组件 设备与巡检 设备 网关 巡检 翻页",
            ),
            Books => (
                "books",
                "书房",
                "导入电子书或查找书源",
                "阅读 小说 翻页 书源 电子书 漫画 笔记 txt epub",
            ),
            Music => (
                "music",
                "音乐",
                "添加本地音乐或连接飞牛",
                "网易云 飞牛 歌词 播放器 本机 歌曲 nas",
            ),
            Feeds => (
                "feeds",
                "RSS 阅读",
                "添加订阅源或连接 FreshRSS",
                "订阅源 新闻 博文 未读 视频 freshrss 维护",
            ),
            Interests => (
                "interests",
                "兴趣馆",
                "保存链接或导入公开收藏夹",
                "收藏夹 导入 回顾 github b站 哔哩哔哩",
            ),
            Blog => (
                "blog",
                "博客工作室",
                "撰写文章，整理草稿",
                "写作 编辑 发布 studio 选题工作台 下期 github 雷达",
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
                "查看本机负载、网关与巡检详情",
                "服务器 主机 设备详情 网关 巡检 备份 NAS 巡查 事件 手机 配对 连接 mac cpu 内存",
            ),
            Ai => (
                "ai",
                "AI 订阅",
                "连接服务或导入用量快照",
                "余额 codex 用量 模型",
            ),
            Nodes => (
                "nodes",
                "节点管理",
                "添加套餐，跟踪流量和到期时间",
                "流量 自有节点 订阅",
            ),
            Tools => (
                "tools",
                "电脑工具",
                if cfg!(windows) {
                    "本机管理与远程连接"
                } else {
                    "连接 Windows 电脑助手"
                },
                "配对 电脑助手 本机 快捷操作 rustdesk bettbox pc1 tailscale",
            ),
            Sync => (
                "sync",
                "同步",
                "配对设备或在局域网传文件",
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
        let mut haystack = format!("{id} {title} {hint} {terms}").to_lowercase();
        if self == Devices {
            haystack.push_str(" 飞牛网关 nas 线路 容器 docker");
        }
        text.split_whitespace()
            .all(|w| haystack.contains(&w.to_lowercase()))
    }
    pub fn is_module(self) -> bool {
        MODULES.contains(&self)
    }

    // Summaries belong to the source pages. Only collapse their known empty
    // states in the UI, never a title that happens to contain zeros.
    pub fn card_summary(self, store: &Store) -> Option<(String, String)> {
        let (title, detail) = self.summary(store)?;
        let title = title.trim();
        if matches!(
            (self, title),
            (Interests, "0 条收藏" | "添加收藏")
                | (Ai, "0 项 AI 订阅" | "添加用量来源")
                | (Blog, "0 篇本机副本" | "本机写作")
                | (Nodes, "0 个套餐" | "添加订阅或到期日")
                | (Devices, "设备管理" | "查看本机负载")
                | (Sync, "尚未配对")
        ) {
            return None;
        }
        let placeholder = title == self.title();
        let info = detail
            .split('·')
            .map(str::trim)
            .filter(|value| {
                !value.is_empty()
                    && !matches!(
                        (self, *value),
                        (Books, "0 本藏书" | "读完 0 本")
                            | (Music, "0 首音乐" | "0 张歌单")
                            | (Feeds, "0 篇未读" | "0 个来源")
                            | (Interests, "0 条有日期" | "0 个新版本")
                            | (Blog, "文章 0" | "知识库 0")
                            | (Sync, "0 类内容" | "0 项待核对")
                    )
            })
            .collect::<Vec<_>>()
            .join("  ·  ");
        if placeholder {
            return (!info.is_empty()).then_some((info, String::new()));
        }
        Some((
            title.to_owned(),
            if info == title { String::new() } else { info },
        ))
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
                if page==Books {
                    if let Some(state)=self.books.as_mut(){state.ui_with_music(ui,cx,self.music.as_deref_mut());}
                    return;
                }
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
                if page==Books{if let Some(music)=self.music.as_mut(){music.close_audiobooks(&mut cx);}}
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
