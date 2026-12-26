use yomoku_core::dictionary::{
    DictionaryCandidates, Reading, Sense, Spelling, Translation, WordCandidate, WordEntry,
    WordFormMatch,
};

fn spelling(text: &str) -> Spelling {
    Spelling {
        text: text.into(),
        ke_inf: vec![],
        ke_pri: vec![],
    }
}

fn reading(text: &str, restrictions: &[&str], no_kanji: bool) -> Reading {
    Reading {
        text: text.into(),
        no_kanji,
        re_restr: restrictions.iter().map(|s| (*s).into()).collect(),
        re_inf: vec![],
        re_pri: vec![],
    }
}

fn sense(spellings: &[&str], readings: &[&str]) -> Sense {
    Sense {
        stagk: spellings.iter().map(|s| (*s).into()).collect(),
        stagr: readings.iter().map(|s| (*s).into()).collect(),
        pos: vec!["noun".into()],
        field: vec![],
        misc: vec![],
        s_inf: vec![],
        dial: vec![],
        xref: vec![],
        ant: vec![],
        loan_sources: vec![],
        glosses: vec![Translation {
            text: "synthetic".into(),
            lang: "eng".into(),
            g_type: None,
            g_gend: None,
        }],
    }
}

fn entry() -> WordEntry {
    WordEntry {
        kanji: vec![spelling("試験語"), spelling("試験語𠮷")],
        readings: vec![
            reading("しけんご", &[], false),
            reading("ためしご", &["試験語"], false),
            reading("テスト", &[], true),
        ],
        senses: vec![
            sense(&[], &[]),
            sense(&["試験語"], &["ためしご"]),
            sense(&["試験語𠮷"], &["しけんご"]),
            sense(&[], &["テスト"]),
        ],
    }
}

fn with_priority(spelling_tags: &[&str], reading_tags: &[&str]) -> WordEntry {
    let mut entry = entry();
    entry.kanji[0].ke_pri = spelling_tags.iter().map(|tag| (*tag).into()).collect();
    entry.readings[0].re_pri = reading_tags.iter().map(|tag| (*tag).into()).collect();
    entry
}

fn candidate(entry_id: i64, entry: WordEntry, forms: &[&str]) -> WordCandidate {
    WordCandidate {
        entry_id,
        forms: forms
            .iter()
            .map(|&form| WordFormMatch {
                form: form.into(),
                matches: entry.matches(form),
            })
            .collect(),
        entry,
    }
}

fn word_ids(candidates: &DictionaryCandidates) -> Vec<i64> {
    candidates.words.iter().map(|word| word.entry_id).collect()
}

#[test]
fn written_query_keeps_all_readings_and_applies_both_sense_restrictions() {
    let entry = entry();
    let found = entry.matches("試験語");
    assert_eq!(found.len(), 2);
    assert_eq!(found[0].reading.reading_index, 0);
    assert_eq!(found[0].sense_indices, [0]);
    assert_eq!(found[1].reading.reading_index, 1);
    assert_eq!(found[1].sense_indices, [0, 1]);
    let other = entry.matches("試験語𠮷");
    assert_eq!(other.len(), 1);
    assert_eq!(other[0].sense_indices, [0, 2]);
    assert_eq!(entry, self::entry()); // Selection does not edit the payload.
}

#[test]
fn kana_query_keeps_all_allowed_spellings_without_leaking_restricted_readings() {
    let entry = entry();
    let found = entry.matches("しけんご");
    assert_eq!(found.len(), 2);
    assert_eq!(found[0].reading.spelling_index, Some(0));
    assert_eq!(found[0].sense_indices, [0]);
    assert_eq!(found[1].reading.spelling_index, Some(1));
    assert_eq!(found[1].sense_indices, [0, 2]);
    let limited = entry.matches("ためしご");
    assert_eq!(limited.len(), 1);
    assert_eq!(limited[0].sense_indices, [0, 1]);
}

#[test]
fn no_kanji_and_kana_only_do_not_satisfy_spelling_restrictions() {
    let mut entry = entry();
    let found = entry.matches("テスト");
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].reading.spelling_index, None);
    assert_eq!(found[0].sense_indices, [0, 3]);
    entry.kanji.clear();
    let found = entry.matches("しけんご");
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].reading.spelling_index, None);
    assert_eq!(found[0].sense_indices, [0]);
}

#[test]
fn selection_is_exact_including_kana_script_combining_and_nul() {
    let mut entry = entry();
    entry.readings.push(reading("か\u{3099}", &[], true));
    for form in ["シケンゴ", "試験", "試験語\0", "が", "' OR 1=1 --"] {
        assert!(entry.matches(form).is_empty(), "{form:?}");
    }
    assert_eq!(entry.matches("か\u{3099}").len(), 1);
}

#[test]
fn impossible_sense_pair_is_not_displayable_and_ambiguous_form_is_not_duplicated() {
    let mut entry = entry();
    entry.senses = vec![sense(&["試験語𠮷"], &["ためしご"])];
    assert!(entry.matches("試験語").is_empty());
    entry.senses = vec![sense(&[], &[])];
    entry.readings[0].text = "試験語".into();
    let found = entry.matches("試験語");
    assert_eq!(found.len(), 3); // Two spelling pairs for reading 0, one for reading 1.
    assert_ne!(found[0].reading, found[1].reading);
}

#[test]
fn star_requires_a_qualifying_tag_on_the_matched_pair() {
    for tag in ["ichi1", "news1", "gai1", "spec1", "spec2"] {
        let mut entry = with_priority(&[tag], &[tag]);
        assert!(entry.matches("試験語")[0].high_priority, "{tag}");
        entry.readings[2].re_pri = vec![tag.into()];
        assert!(entry.matches("テスト")[0].high_priority, "{tag}");
    }
    for tag in ["news2", "ichi2", "gai2", "nf01", "unknown"] {
        let entry = with_priority(&[tag], &[tag]);
        assert!(!entry.matches("試験語")[0].high_priority, "{tag}");
    }
    let mut entry = with_priority(&["ichi1"], &["news1"]);
    entry.kanji[1].ke_pri = vec!["news1".into()];
    assert!(!entry.matches("試験語")[0].high_priority);
    assert!(!entry.matches("試験語")[1].high_priority);
}

#[test]
fn frequency_uses_the_best_licensed_pair_then_star_and_entry_id() {
    let surface = "試験語";
    let base = "テスト";
    let word = |id, entry| candidate(id, entry, &[surface]);
    let mut multiple_pairs = with_priority(&["nf10", "nf02"], &["nf10"]);
    multiple_pairs.readings[1].re_pri = vec!["nf02".into()];
    let mut unrelated = with_priority(&["nf01", "nf1"], &["nf1"]);
    unrelated.kanji[1].ke_pri = vec!["nf01".into(), "spec1".into()];
    unrelated.readings[0].re_pri.push("spec1".into());
    unrelated.readings[2].re_pri = vec!["nf01".into(), "spec1".into()];
    let tags = |tags: &[&str]| with_priority(tags, tags);
    let mut candidates = DictionaryCandidates {
        surface: surface.into(),
        dictionary_form: Some(base.into()),
        words: vec![
            word(6, tags(&["nf03"])),
            word(2, entry()),
            word(7, tags(&["nf03", "news1"])),
            word(4, tags(&["nf03"])),
            candidate(1, unrelated, &[surface, base]),
            word(8, multiple_pairs),
            word(3, tags(&["spec1"])),
            candidate(9, tags(&[]), &[base]),
        ],
        names: vec![],
    };
    candidates.rank_word_frequency();
    assert_eq!(word_ids(&candidates), [8, 7, 4, 6, 3, 1, 2, 9]);
    assert!(candidates.words[5].forms[1].matches[0].high_priority);
}

#[test]
fn frequency_uses_reading_tags_for_kana_only_pairs_and_excludes_inapplicable_senses() {
    let form = "しけんご";
    let mut restricted = with_priority(&["nf01"], &["nf01"]);
    restricted.readings[0].re_restr.clear();
    restricted.senses = vec![sense(&["試験語𠮷"], &[])];
    let mut kana_only = with_priority(&[], &["nf02"]);
    kana_only.readings[0].no_kanji = true;
    let mut candidates = DictionaryCandidates {
        surface: form.into(),
        dictionary_form: None,
        words: vec![
            candidate(1, restricted, &[form]),
            candidate(2, kana_only, &[form]),
        ],
        names: vec![],
    };
    candidates.rank_word_frequency();
    assert_eq!(word_ids(&candidates), [2, 1]);
}

#[test]
fn verb_ranking_keeps_exact_surface_first_and_uses_only_applicable_base_senses() {
    let surface = "試験語𠮷";
    let base = "試験語";
    let mut restricted = with_priority(&["nf01"], &["nf01"]);
    restricted.senses[2].pos = vec!["Ichidan verb".into()];
    let mut verb = with_priority(&["nf48"], &["nf48"]);
    verb.senses[0].pos = vec!["Ichidan verb".into()];
    let mut candidates = DictionaryCandidates {
        surface: surface.into(),
        dictionary_form: Some(base.into()),
        words: vec![
            candidate(4, entry(), &[surface, base]),
            candidate(1, restricted, &[base]),
            candidate(2, verb, &[base]),
            candidate(3, with_priority(&["nf02"], &["nf02"]), &[base]),
        ],
        names: vec![],
    };
    candidates.rank_word_frequency();
    assert_eq!(word_ids(&candidates), [4, 1, 3, 2]);
    assert_eq!(candidates.verb_base_to_check(), Some(base));
    candidates.prefer_verb_base(base);
    assert_eq!(candidates.verb_base_to_check(), None);
    assert_eq!(word_ids(&candidates), [4, 2, 1, 3]);
}

#[test]
fn components_preserve_surfaces_base_forms_and_exact_offsets_for_discovery() {
    use yomoku_core::{
        analysis::AnalyzedToken,
        dictionary::component_parts,
        document::{TextAnchor, TextRange},
        vocabulary::Surface,
    };
    let token = |surface: &str, base: Option<&str>, start: i64, japanese| AnalyzedToken {
        anchor: TextAnchor {
            source_id: 1.try_into().unwrap(),
            chapter_id: 1.try_into().unwrap(),
            range: TextRange {
                start: start.try_into().unwrap(),
                end: (start + surface.len() as i64).try_into().unwrap(),
            },
        },
        surface: surface.into(),
        dictionary_form: base.map(|form| Surface::new(form).unwrap()),
        reading: None,
        is_japanese: japanese,
    };
    let early = token("食べた", Some("食べる"), 0, true);
    let late = token("食べた", Some("食べる"), 20, true);
    let sources = component_parts(
        vec![
            token("ignored-long-text", None, 0, false),
            token("猫", None, 30, true),
            late,
            token("東京都", None, 10, true),
            early.clone(),
            token("猫", None, 40, true),
        ],
        0.try_into().unwrap(),
    );
    assert_eq!(
        sources
            .iter()
            .map(|source| source.surface.as_str())
            .collect::<Vec<_>>(),
        ["猫", "食べた", "東京都", "食べた", "猫"]
    );
    assert_eq!(sources[3].range, early.anchor.range);
    assert_eq!(sources[3].dictionary_form.as_deref(), Some("食べる"));
    assert_eq!(i64::from(sources[0].range.start), 30);
}
