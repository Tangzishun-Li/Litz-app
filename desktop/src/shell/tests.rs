use super::*;
use crate::shared::Store;
use pages::Page::*;
use prefs::set_enabled;

#[test]
fn dock_swaps_hides_and_recovers_without_erasing_data() {
    let mut store = Store::memory();
    assert!(!live(&store, Ledger));
    let mut prefs = Prefs::load(&store);
    prefs.pin(0, Music);
    assert_eq!(prefs.dock, [Music, Library, Books]);
    prefs.pin(1, Feeds);
    store.put(DESK, &prefs).unwrap();
    store.put("music.fixture.v1", &17).unwrap();
    set_enabled(&mut store, Music, false).unwrap();
    assert!(!live(&store, Music));
    assert_eq!(Prefs::load(&store).dock, [Music, Feeds, Books]);
    set_enabled(&mut store, Music, true).unwrap();
    assert_eq!(store.get::<usize>("music.fixture.v1"), Some(17));
    assert!(live(&store, Music));
    assert!(!live(&store, Ledger));
}

#[test]
fn root_routes_are_unique_and_non_disableable() {
    let mut store = Store::memory();
    for p in Page::all() {
        assert_eq!(Page::parse(p.id()), Some(p));
        set_enabled(&mut store, p, false).unwrap();
        assert_eq!(live(&store, p), !p.is_module());
    }
}
