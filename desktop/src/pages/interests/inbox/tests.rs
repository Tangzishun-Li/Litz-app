use super::*;
use github::{Kind, Notice, Pull};

fn cx(store: &mut Store) -> Context<'_> {
    Context {
        store,
        query: "",
        notice: None,
        navigate: None,
    }
}

fn sample_auth(remember: bool) -> Auth {
    Auth {
        account: Account {
            login: "demo-user".into(),
            id: 301,
        },
        token: Zeroizing::new("synthetic-only".into()),
        remember,
    }
}

fn sample_mail() -> Mail {
    let rows = [
        (
            "mention",
            Kind::Pull,
            "studio-demo/aurora",
            "为播放队列增加键盘快捷键",
        ),
        (
            "review_requested",
            Kind::Pull,
            "lab-demo/reader",
            "调整阅读器在宽屏下的默认行距",
        ),
        (
            "team_mention",
            Kind::Issue,
            "garden-demo/photos",
            "按年份筛选时保留当前位置",
        ),
        (
            "assign",
            Kind::Issue,
            "studio-demo/aurora",
            "离线专辑的封面偶尔没有显示",
        ),
        (
            "subscribed",
            Kind::Release,
            "tools-demo/writer",
            "发布 1.4 版，支持 Markdown 表格",
        ),
        (
            "ci_activity",
            Kind::Other,
            "lab-demo/reader",
            "桌面版构建完成",
        ),
    ]
    .into_iter()
    .enumerate()
    .map(|(i, (reason, kind, repo, title))| Notice {
        id: i.to_string(),
        repo: repo.into(),
        title: title.into(),
        kind,
        reason: reason.into(),
        updated: 1798250400000 - i as i64 * 3600000,
        link: "https://github.com/notifications".into(),
    })
    .collect();
    Mail {
        rows,
        partial: false,
        interval: 60,
    }
}

fn demo_atlas() -> Atlas {
    let mut atlas = Atlas::default();
    for (idx, (repo, caption, language, tag)) in [
        (
            "studio-demo/aurora",
            "多设备音乐播放和离线收藏",
            "Rust",
            "v2.4.0",
        ),
        (
            "lab-demo/reader",
            "整理文章与标注的本地阅读器",
            "Kotlin",
            "v1.8.2",
        ),
        (
            "garden-demo/photos",
            "按时间整理相册和旅行笔记",
            "TypeScript",
            "v3.6.1",
        ),
    ]
    .into_iter()
    .enumerate()
    {
        let mut row = import::link(&format!("https://github.com/{repo}"), 1798056000000).unwrap();
        row.saved = date("2026-12-18");
        row.watch = true;
        row.language = language.into();
        row.caption = caption.into();
        row.stars = Some([1340, 428, 2870][idx]);
        row.release = Some(Release {
            tag: tag.into(),
            label: String::new(),
            day: date(["2026-12-26", "2026-12-25", "2026-12-20"][idx]),
            unseen: idx != 2,
        });
        atlas.edit().rows.insert(row.key.clone(), row);
    }
    atlas
}

fn sample_page(store: &mut Store) -> Interests {
    store.put(KEY, &demo_atlas()).unwrap();
    let mut page = Interests::default();
    page.tick(&egui::Context::default(), &mut cx(store));
    let board = &mut page.board;
    board.accept_mail(store, "", Ok((sample_auth(false), sample_mail())));
    board.open(Pane::Feed, Section::Projects);
    board.poll_after = None;
    board.public_time = Some(1798250400000);
    board.private_time = board.public_time;
    for (i, repo) in board.repos.iter().enumerate() {
        board.pulls.insert(
            repo.key.clone(),
            Pulls {
                count: [5, 7, 12][i],
                partial: false,
                latest: Some(Pull {
                    number: [19, 53, 128][i],
                    title: [
                        "补充相册日期筛选",
                        "支持阅读进度快速跳转",
                        "为播放队列增加键盘快捷键",
                    ][i]
                        .into(),
                    updated: 1798246800000,
                }),
            },
        );
    }
    page
}

#[test]
fn switching_accounts_dropping_work_and_forgetting_are_isolated() {
    let mut store = Store::memory();
    let mut page = sample_page(&mut store);
    let key = account_key("");
    assert!(store.secret(&key).is_none());
    page.board
        .accept_mail(&mut store, "", Ok((sample_auth(true), sample_mail())));
    // A session-only login never persists implicitly on refresh.
    assert!(store.secret(&key).is_none());
    page.board.disconnect(&mut store, "").unwrap();
    page.board
        .accept_mail(&mut store, "", Ok((sample_auth(true), sample_mail())));
    assert!(store.secret(&key).is_some());
    assert!(store.snapshot(MODULE).is_empty());
    assert!(!serde_json::to_string(&store.get::<Atlas>(KEY).unwrap())
        .unwrap()
        .contains("demo-user"));
    let mut auth = sample_auth(false);
    assert_eq!(
        auth.identify(&serde_json::json!({"id":310,"login":"other"})),
        Err(Problem::Auth)
    );
    let (send, result) = oneshot::channel();
    let (cancel, mut stop) = oneshot::channel();
    page.board.private = Some(Pending {
        result,
        _cancel: cancel,
    });
    let mut next = page.atlas.clone();
    next.spaces.insert("second".into(), Space::default());
    next.current = "second".into();
    page.commit(&mut store, next, false).unwrap();
    assert!(stop
        .try_recv()
        .is_err_and(|e| e == oneshot::error::TryRecvError::Closed));
    assert!(send.send(Ok((sample_auth(false), sample_mail()))).is_err());
    assert!(page.board.auth.is_none() && page.board.mail.is_none());
    let mut next = page.atlas.clone();
    next.current.clear();
    page.commit(&mut store, next, false).unwrap();
    assert!(page.board.auth.is_some() && page.board.mail.is_none());
    page.board.disconnect(&mut store, "").unwrap();
    assert!(store.secret(&key).is_none() && store.get::<Account>(&key).is_none());
    page.deactivate(&mut cx(&mut store));
    assert!(!page.board.busy() && page.board.mail.is_none() && page.board.repos.is_empty());
    assert_eq!(store.get::<Atlas>(KEY).unwrap().active().rows.len(), 3);
}

#[test]
fn unread_counts_overlap_without_double_counting_or_erasing_on_network_failure() {
    let mut store = Store::memory();
    let mut page = sample_page(&mut store);
    let rows = &page.board.mail.as_ref().unwrap().rows;
    for (section, expected) in [
        (Section::Unread, 6),
        (Section::Mentions, 1),
        (Section::Teams, 1),
        (Section::Releases, 1),
        (Section::Reviews, 1),
        (Section::Pulls, 2),
        (Section::Issues, 2),
        (Section::Other, 1),
    ] {
        assert_eq!(rows.iter().filter(|n| section.accepts(n)).count(), expected);
    }
    page.board
        .accept_mail(&mut store, "", Err(Problem::Offline));
    assert_eq!(page.board.mail.as_ref().unwrap().rows.len(), 6);
    assert!(!page.board.private_error.is_empty());
    page.board.accept_mail(&mut store, "", Err(Problem::Auth));
    assert!(page.board.mail.is_none() && page.board.auth_paused);
    page.board
        .accept_mail(&mut store, "", Ok((sample_auth(false), sample_mail())));
    assert!(!page.board.auth_paused && page.board.mail.is_some());
}

#[test]
fn release_baseline_changes_and_unsubscribed_results_are_separate_from_pulls() {
    let mut store = Store::memory();
    let mut page = sample_page(&mut store);
    assert_eq!(page.board.total(), Some((24, false)));
    let repo = page.board.repos[0].clone();
    let update = |tag: &str| Project {
        repo: repo.clone(),
        pulls: Err(Problem::Offline),
        release: Ok(Some(Release {
            tag: tag.into(),
            label: String::new(),
            day: None,
            unseen: false,
        })),
    };
    page.atlas.edit().rows.get_mut(&repo.key).unwrap().release = None;
    page.apply_projects(&mut store, vec![update("v1")]).unwrap();
    assert!(!page.atlas.active().rows[&repo.key].fresh());
    page.apply_projects(&mut store, vec![update("v2")]).unwrap();
    assert!(page.atlas.active().rows[&repo.key].fresh());
    assert_eq!(page.board.total(), Some((24, false)));
    assert!(!page.board.public_error.is_empty());
    page.board.open(Pane::Manage, Section::Projects);
    page.board.filter = repo.name.clone();
    page.toggle_subscription(&mut store, &repo.key).unwrap();
    assert_eq!(page.board.filter, repo.name);
    page.apply_projects(&mut store, vec![update("v3")]).unwrap();
    assert_eq!(page.board.total(), Some((19, false)));
    assert_eq!(
        page.atlas.active().rows[&repo.key]
            .release
            .as_ref()
            .unwrap()
            .tag,
        "v2"
    );
    page.toggle_subscription(&mut store, &repo.key).unwrap();
    assert_eq!(page.board.total(), Some((19, true)));
}

#[test]
fn dashboard_resizes_and_synthetic_profiles_make_no_requests() {
    let ctx = egui::Context::default();
    crate::shell::configure(&ctx);
    let mut store = Store::memory();
    let mut page = sample_page(&mut store);
    page.board.auto = true;
    for width in [340., 580., 916., 1458.] {
        ctx.set_theme(if width == 916. {
            egui::Theme::Dark
        } else {
            egui::Theme::Light
        });
        for (pane, section) in [
            (Pane::Feed, Section::Projects),
            (Pane::Feed, Section::Mentions),
            (Pane::Manage, Section::Projects),
            (Pane::Account, Section::Unread),
        ] {
            page.board.open(pane, section);
            let _ = ctx.run(
                egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        egui::vec2(width, 950.),
                    )),
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        page.ui(ui, &mut cx(&mut store));
                        assert!(
                            ui.min_rect().width() <= width + 1.,
                            "{} > {width}",
                            ui.min_rect().width()
                        );
                    });
                },
            );
            assert!(!page.board.busy());
        }
    }
}

#[test]
fn clicking_mention_opens_the_filtered_feed_or_the_connection_form() {
    use egui::{Event, PointerButton};
    let ctx = egui::Context::default();
    crate::shell::configure(&ctx);
    let mut store = Store::memory();
    let mut page = sample_page(&mut store);
    for connected in [true, false] {
        if !connected {
            page.board.disconnect(&mut store, "").unwrap();
        }
        let mut frame = |events| {
            ctx.run(
                egui::RawInput {
                    events,
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        egui::vec2(1240., 890.),
                    )),
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        page.ui(ui, &mut cx(&mut store));
                    });
                },
            )
        };
        let pos = frame(vec![])
            .shapes
            .into_iter()
            .find_map(|shape| match shape.shape {
                egui::Shape::Text(t) if t.galley.text() == "提到我" => {
                    Some(t.pos + egui::vec2(14., 8.))
                }
                _ => None,
            })
            .expect("mention card");
        for pressed in [true, false] {
            let _ = frame(vec![
                Event::PointerMoved(pos),
                Event::PointerButton {
                    pos,
                    button: PointerButton::Primary,
                    pressed,
                    modifiers: Default::default(),
                },
            ]);
        }
        assert!(page.board.section == Section::Mentions);
        if !connected {
            assert!(page.board.pane == Pane::Account);
            page.board
                .accept_mail(&mut store, "", Ok((sample_auth(false), sample_mail())));
        }
        assert!(page.board.pane == Pane::Feed && page.board.section == Section::Mentions);
        assert!(page.board.back() && page.board.section == Section::Projects);
    }
}
