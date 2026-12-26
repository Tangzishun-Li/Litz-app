use super::super::content;
use super::*;

fn set(b: &mut [u8], at: usize, x: usize) {
    b[at..at + 4].copy_from_slice(&(x as u32).to_be_bytes());
}
fn two(b: &mut [u8], at: usize, x: usize) {
    b[at..at + 2].copy_from_slice(&(x as u16).to_be_bytes());
}
fn header(total: usize, version: usize, comp: usize) -> Vec<u8> {
    let mut h = vec![0; 320];
    two(&mut h, 0, comp);
    set(&mut h, 4, total);
    two(&mut h, 8, 1);
    two(&mut h, 10, 4096);
    h[16..20].copy_from_slice(b"MOBI");
    set(&mut h, 20, 240);
    set(&mut h, 28, 65001);
    set(&mut h, 36, version);
    set(&mut h, 84, 296);
    set(&mut h, 88, 6);
    set(&mut h, 128, 64);
    h[256..260].copy_from_slice(b"EXTH");
    set(&mut h, 260, 26);
    set(&mut h, 264, 1);
    set(&mut h, 268, 100);
    set(&mut h, 272, 14);
    h[276..282].copy_from_slice("林舟".as_bytes());
    h[296..302].copy_from_slice("潮汐".as_bytes());
    h
}
fn pdb(records: &[&[u8]]) -> Vec<u8> {
    let mut data = vec![0; 80 + 8 * records.len()];
    data[60..68].copy_from_slice(b"BOOKMOBI");
    two(&mut data, 76, records.len());
    for (i, record) in records.iter().enumerate() {
        let offset = data.len();
        set(&mut data, 78 + 8 * i, offset);
        data.extend_from_slice(record);
    }
    data
}

#[test]
fn unencrypted_text_uses_visible_paragraphs_and_book_metadata() {
    let text="<h1>第一章 风声</h1><p>临海小镇</p><script>不执行</script><p hidden>不显示</p><p>潮声近了</p>";
    let head = header(text.len(), 6, 1);
    let src = pdb(&[&head, text.as_bytes()]);
    for ext in ["azw", "mobi", "azw3"] {
        let doc = content::parse(&src, ext).unwrap();
        assert_eq!(doc.title, "潮汐");
        assert_eq!(doc.author, "林舟");
        assert_eq!(doc.chapters[0].title, "第一章 风声");
        assert_eq!(doc.chapters[0].lines, ["临海小镇", "潮声近了"]);
        assert!(doc.chapters[0].pictures.is_empty());
    }
}
#[test]
fn record_trailers_and_palmdoc_backreferences_stay_in_bounds() {
    let mut header = header(10, 6, 2);
    set(&mut header, 240, 3);
    let packed = [3, b'a', b'b', b'c', 0x80, 0x1a, 0xc1, 0, 1, 2, 0x83];
    let doc = read(&pdb(&[&header, &packed])).unwrap();
    assert_eq!(doc.chapters[0].lines, ["abcabcab A"]);
    let mut old = b"abc".to_vec();
    assert!(codec::palm(&[0x80, 0x18], &mut old, 6).is_err());
    assert!(codec::palm(&[7, b'b'], &mut old, 6).is_err());
    assert!(codec::body(&[0xff], 2).is_err());
    assert!(codec::body(&[3], 1).is_err());
}

fn index(tags: &[u8], entry: &[u8]) -> (Vec<u8>, Vec<u8>) {
    let mut h = vec![0; 68];
    h[0..4].copy_from_slice(b"INDX");
    set(&mut h, 4, 56);
    set(&mut h, 24, 1);
    h[56..60].copy_from_slice(b"TAGX");
    set(&mut h, 60, 12 + tags.len());
    set(&mut h, 64, 1);
    h.extend_from_slice(tags);
    let mut row = vec![0; 56];
    row[0..4].copy_from_slice(b"INDX");
    set(&mut row, 20, 56 + entry.len());
    set(&mut row, 24, 1);
    row.extend_from_slice(entry);
    row.extend_from_slice(b"IDXT\0\x38");
    (h, row)
}

#[test]
fn azw3_reassembles_fragments_and_ignores_non_text_flows() {
    let raw = b"<p> </p>rain.unused{display:flex;}";
    let mut h = header(raw.len(), 8, 1);
    set(&mut h, 192, 6);
    set(&mut h, 196, 2);
    set(&mut h, 252, 2);
    set(&mut h, 248, 4);
    let (s, t) = index(&[1, 1, 1, 0, 6, 2, 2, 0], &[1, b'a', 3, 129, 128, 136]);
    let (f, mut g) = index(&[6, 2, 1, 0], &[1, b'3', 1, 128, 132]);
    let mut flows = vec![0; 28];
    flows[..4].copy_from_slice(b"FDST");
    set(&mut flows, 4, 12);
    set(&mut flows, 8, 2);
    set(&mut flows, 16, 12);
    set(&mut flows, 20, 12);
    set(&mut flows, 24, raw.len());
    let doc = read(&pdb(&[&h, raw, &s, &t, &f, &g, &flows])).unwrap();
    assert_eq!(doc.chapters[0].lines, ["rain"]);
    g[57] = b'9';
    assert!(read(&pdb(&[&h, raw, &s, &t, &f, &g, &flows])).is_err());
}

#[test]
fn compressed_dictionary_and_cycles_are_bounded() {
    let mut h = header(4, 6, 17480);
    set(&mut h, 112, 2);
    set(&mut h, 116, 2);
    let mut lookup = vec![0; 16 + 1024 + 256];
    lookup[..4].copy_from_slice(b"HUFF");
    set(&mut lookup, 8, 16);
    set(&mut lookup, 12, 1040);
    set(&mut lookup, 16, 0x88);
    let mut words = vec![0; 20];
    words[..4].copy_from_slice(b"CDIC");
    set(&mut words, 4, 16);
    set(&mut words, 8, 1);
    set(&mut words, 12, 1);
    two(&mut words, 16, 2);
    two(&mut words, 18, 0x8004);
    words.extend_from_slice(b"snow");
    let doc = read(&pdb(&[&h, &[0], &lookup, &words])).unwrap();
    assert_eq!(doc.chapters[0].lines, ["snow"]);
    two(&mut words, 18, 1);
    words[20] = 0;
    assert!(read(&pdb(&[&h, &[0], &lookup, &words])).is_err());
}

#[test]
fn rejects_protected_and_truncated_inputs_before_opening() {
    let mut h = header(3, 6, 1);
    for protection in [1, 2, 3] {
        two(&mut h, 12, protection);
        assert!(read(&pdb(&[&h, b"abc"])).err().unwrap().contains("保护"));
    }
    two(&mut h, 12, 0);
    set(&mut h, 4, TEXT_LIMIT + 1);
    assert!(read(&pdb(&[&h, b"abc"])).is_err());
    set(&mut h, 4, 3);
    let raw = pdb(&[&h, b"abc"]);
    for size in 0..raw.len() {
        assert!(read(&raw[..size]).is_err());
    }
    let mut bad = raw;
    set(&mut bad, 86, 64);
    assert!(read(&bad).is_err());
}
