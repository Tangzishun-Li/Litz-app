//! Parse only the repository identifier. Never retain tracking parameters,
//! surrounding clipboard text or a supplied host for the Studio request.
use crate::pages::interests::repo_valid;
use std::collections::HashSet;

pub(super) fn repo(raw: &str) -> Option<&str> {
    let raw = raw.trim();
    if raw
        .chars()
        .any(|c| c.is_whitespace() || c.is_control() || c == '\\')
    {
        return None;
    }
    let name = if let Some((scheme, rest)) = raw.split_once("://") {
        let (host, path) = rest.split_once('/')?;
        if !scheme.eq_ignore_ascii_case("https") || !host.eq_ignore_ascii_case("github.com") {
            return None;
        }
        let path = path.split(['?', '#']).next()?;
        path.strip_suffix('/').unwrap_or(path)
    } else {
        raw
    };
    let name = name.strip_suffix(".git").unwrap_or(name);
    (repo_valid(name) && !name.ends_with(".git")).then_some(name)
}

pub(super) fn radar(text: &str) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut names = Vec::new();
    for line in text.lines() {
        // Bare names are accepted on their own line. In prose only match
        // standalone GitHub links, including Markdown link destinations.
        let bare = line
            .trim()
            .trim_start_matches(['-', '*', '•', '·', '#'])
            .trim();
        let tokens = line.split(|c: char| {
            c.is_whitespace() || "()[]<>\"'\x60，。！？【】：（）《》".contains(c)
        });
        for name in repo(bare).into_iter().chain(tokens.filter_map(|part| {
            if !part.contains("://") {
                return None;
            }
            repo(part.trim_end_matches([',', ';', '.', '!']))
        })) {
            if seen.insert(name.to_ascii_lowercase()) {
                names.push(name.to_owned());
            }
        }
    }
    names
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_canonical_github_names_leave_the_importer() {
        assert_eq!(repo("  Demo-Org/Kit.x  "), Some("Demo-Org/Kit.x"));
        assert_eq!(
            repo("https://GITHUB.com/Demo/Kit.git/?from=demo#readme"),
            Some("Demo/Kit")
        );
        for raw in [
            "http://github.com/a/b",
            "https://github.com.evil.invalid/u/p",
            "https://abc@github.com/u/p",
            "https://github.com:444/u/p",
            "https://github.com/a/b/issues/1",
            "https://github.com/a/../demo",
            "https://github.com//a/b",
            "https://github.com/a/%2E%2E",
            "https://github.com/a\\b/c",
            "https://github.com/a\nb/c",
            "a/..",
            "a//name",
            "a--b/c",
            "a/b?extra=1",
            "a/b.git.git",
            "https://github.com/Demo/Repo.git.git/?from=ignored",
        ] {
            assert!(repo(raw).is_none(), "{raw}");
        }
    }

    #[test]
    fn radar_extracts_in_order_without_inline_paths_or_duplicates() {
        let input = "推荐 [工具](https://github.com/Demo/Kit?ref=ignored)。\n\
            - demo/kit\n• Orchard/Notes\n文档：https://github.com/Demo/Three，介绍\n\
            https://bad.invalid/?next=https://github.com/a/b\n文本 local/path test";
        assert_eq!(radar(input), ["Demo/Kit", "Orchard/Notes", "Demo/Three"]);
    }
}
