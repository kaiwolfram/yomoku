//! Dictionary values and exact-form restriction rules. No I/O or analyzer-reading
//! filter: a written surface may have several valid readings. User fallbacks stay
//! separate from immutable built-in payloads.

use std::borrow::Cow;

use serde::{Deserialize, Serialize};

use crate::{analysis::is_decimal_digit, document::TextRange};

/// A proper contiguous part of the original surface. Offsets are relative UTF-8
/// byte positions, just like the reader's other text ranges. Base forms come
/// only from analyzer metadata, never from a guessed substring conjugation.
#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct DictionaryPart {
    pub surface: String,
    pub dictionary_form: Option<String>,
    pub range: crate::document::TextRange,
    pub primary: bool,
}

#[derive(Clone, Debug, Default, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct DictionaryQuery {
    pub surface: String,
    pub dictionary_form: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DictionaryPartContext {
    pub surface: String,
    pub range: TextRange,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct DictionaryPartSelection {
    /// Byte range within the original word, even on a nested sheet.
    pub range: TextRange,
    pub row: Option<crate::vocabulary::VocabularyRow>,
}

#[derive(Clone, Debug, Default, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct DictionaryLookup {
    pub query: DictionaryQuery,
    pub parts: Vec<DictionaryPart>,
    pub part: Option<DictionaryPartSelection>,
    /// Stable while this sheet remains on the stack, including retries.
    pub frame_id: u64,
    pub revision: u64,
    pub loading: bool,
    pub error: Option<crate::storage::DocumentError>,
}

impl DictionaryLookup {
    pub fn new(
        candidates: &DictionaryCandidates,
        parts: Vec<DictionaryPart>,
        revision: u64,
    ) -> Self {
        Self {
            query: DictionaryQuery {
                surface: candidates.surface.clone(),
                dictionary_form: candidates.dictionary_form.clone(),
            },
            parts,
            frame_id: revision,
            revision,
            ..Self::default()
        }
    }
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
pub struct DictionaryPartDetails {
    pub candidates: DictionaryCandidates,
    pub parts: Vec<DictionaryPart>,
    pub row: Option<crate::vocabulary::VocabularyRow>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DictionaryPartStatusCommand {
    pub surface: crate::vocabulary::Surface,
    pub expected_id: Option<crate::document::VocabularyId>,
    pub status: crate::vocabulary::VocabularyStatus,
    pub occurred_at_unix_ms: i64,
}

/// Check worker-supplied offsets before exposing choices or exporting an occurrence.
pub fn valid_parts(surface: &str, parts: &[DictionaryPart]) -> bool {
    parts.iter().enumerate().all(|(index, part)| {
        !part.surface.is_empty()
            && part.surface != surface
            && part.range.slice(surface) == Ok(part.surface.as_str())
            && !part
                .dictionary_form
                .as_ref()
                .is_some_and(|base| base.trim().is_empty())
            && !parts[..index]
                .iter()
                .any(|earlier| earlier.surface == part.surface)
    })
}

/// Preserve each component's written surface, exact occurrence and supplied base.
pub fn component_parts(
    tokens: Vec<crate::analysis::AnalyzedToken>,
    origin: crate::document::TextOffset,
) -> Vec<DictionaryPart> {
    tokens
        .into_iter()
        .filter(|token| token.is_japanese)
        .filter_map(|token| {
            Some(DictionaryPart {
                surface: token.surface,
                dictionary_form: token.dictionary_form.map(|form| form.as_str().to_owned()),
                range: crate::document::TextRange {
                    start: (i64::from(token.anchor.range.start) - i64::from(origin))
                        .try_into()
                        .ok()?,
                    end: (i64::from(token.anchor.range.end) - i64::from(origin))
                        .try_into()
                        .ok()?,
                },
                primary: false,
            })
        })
        .collect()
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[serde(deny_unknown_fields)]
pub struct Spelling {
    pub text: String,
    #[serde(default)]
    pub ke_inf: Vec<String>,
    #[serde(default)]
    pub ke_pri: Vec<String>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[serde(deny_unknown_fields)]
pub struct Reading {
    pub text: String,
    #[serde(default)]
    pub no_kanji: bool,
    #[serde(default)]
    pub re_restr: Vec<String>,
    #[serde(default)]
    pub re_inf: Vec<String>,
    #[serde(default)]
    pub re_pri: Vec<String>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[serde(deny_unknown_fields)]
pub struct Translation {
    pub text: String,
    pub lang: String,
    pub g_type: Option<String>,
    pub g_gend: Option<String>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[serde(deny_unknown_fields)]
pub struct LoanSource {
    pub text: String,
    pub lang: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub wasei: bool,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[serde(deny_unknown_fields)]
pub struct Sense {
    #[serde(default)]
    pub stagk: Vec<String>,
    #[serde(default)]
    pub stagr: Vec<String>,
    #[serde(default)]
    pub pos: Vec<String>,
    #[serde(default)]
    pub field: Vec<String>,
    #[serde(default)]
    pub misc: Vec<String>,
    #[serde(default)]
    pub s_inf: Vec<String>,
    #[serde(default)]
    pub dial: Vec<String>,
    #[serde(default)]
    pub xref: Vec<String>,
    #[serde(default)]
    pub ant: Vec<String>,
    #[serde(default)]
    pub loan_sources: Vec<LoanSource>,
    pub glosses: Vec<Translation>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[serde(deny_unknown_fields)]
pub struct NameGroup {
    #[serde(default)]
    pub name_type: Vec<String>,
    #[serde(default)]
    pub xref: Vec<String>,
    pub translations: Vec<Translation>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[serde(deny_unknown_fields)]
pub struct WordEntry {
    pub kanji: Vec<Spelling>,
    pub readings: Vec<Reading>,
    pub senses: Vec<Sense>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[serde(deny_unknown_fields)]
pub struct NameEntry {
    pub kanji: Vec<Spelling>,
    pub readings: Vec<Reading>,
    pub names: Vec<NameGroup>,
}

/// Indices refer to the original ordered payload, which remains intact.
/// A kana query can select multiple spelling/reading pairs. `None` denotes a
/// kana-only reading, including re_nokanji; it cannot satisfy a stagk restriction.
#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct ReadingMatch {
    pub spelling_index: Option<usize>,
    pub reading_index: usize,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct WordMatch {
    pub reading: ReadingMatch,
    pub sense_indices: Vec<usize>,
    pub high_priority: bool,
}

/// Select every spelling/reading pair licensed by an exact written OR kana form.
/// Never normalize kana, fold Unicode, or select by the analyzer's one reading.
pub fn matching_readings(
    kanji: &[Spelling],
    readings: &[Reading],
    form: &str,
) -> Vec<ReadingMatch> {
    let mut matches = Vec::new();
    for (reading_index, reading) in readings.iter().enumerate() {
        let reading_matches = reading.text == form;
        if reading.no_kanji || kanji.is_empty() {
            if reading_matches {
                matches.push(ReadingMatch {
                    spelling_index: None,
                    reading_index,
                });
            }
            continue;
        }
        for (spelling_index, spelling) in kanji.iter().enumerate() {
            if (reading_matches || spelling.text == form)
                && (reading.re_restr.is_empty() || reading.re_restr.contains(&spelling.text))
            {
                matches.push(ReadingMatch {
                    spelling_index: Some(spelling_index),
                    reading_index,
                });
            }
        }
    }
    matches
}

impl WordEntry {
    fn priority_tags(&self, pair: ReadingMatch) -> impl Iterator<Item = &str> {
        let spelling = pair.spelling_index.map(|index| &self.kanji[index]);
        self.readings[pair.reading_index]
            .re_pri
            .iter()
            .filter(move |tag| spelling.is_none_or(|spelling| spelling.ke_pri.contains(tag)))
            .map(String::as_str)
    }

    /// Keep senses in source order, applying BOTH spelling and reading limits.
    /// Empty-sense pairs are omitted; callers display only these selected senses,
    /// never the entire unfiltered candidate payload.
    pub fn matches(&self, form: &str) -> Vec<WordMatch> {
        matching_readings(&self.kanji, &self.readings, form)
            .into_iter()
            .filter_map(|reading| {
                let spelling = reading.spelling_index.map(|i| &self.kanji[i].text);
                let text = &self.readings[reading.reading_index].text;
                let sense_indices: Vec<_> = self
                    .senses
                    .iter()
                    .enumerate()
                    .filter(|(_, sense)| {
                        (sense.stagk.is_empty()
                            || spelling.is_some_and(|s| sense.stagk.contains(s)))
                            && (sense.stagr.is_empty() || sense.stagr.contains(text))
                    })
                    .map(|(i, _)| i)
                    .collect();
                (!sense_indices.is_empty()).then_some(WordMatch {
                    reading,
                    sense_indices,
                    high_priority: self
                        .priority_tags(reading)
                        .any(|tag| matches!(tag, "ichi1" | "news1" | "gai1" | "spec1" | "spec2")),
                })
            })
            .collect()
    }
}

/// Each candidate retains all upstream fields and applicable per-form indices.
/// Concrete word/name types keep the generated bridge schema unambiguous.
#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct WordCandidate {
    /// Positive source-scoped ID; word and name IDs may overlap.
    pub entry_id: i64,
    pub entry: WordEntry,
    pub forms: Vec<WordFormMatch>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct WordFormMatch {
    pub form: String,
    pub matches: Vec<WordMatch>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct NameCandidate {
    /// Positive source-scoped ID; word and name IDs may overlap.
    pub entry_id: i64,
    pub entry: NameEntry,
    pub forms: Vec<NameFormMatch>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct NameFormMatch {
    pub form: String,
    pub matches: Vec<ReadingMatch>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct DictionaryCandidates {
    pub surface: String,
    pub dictionary_form: Option<String>,
    pub words: Vec<WordCandidate>,
    pub names: Vec<NameCandidate>,
}

impl DictionaryCandidates {
    /// The index groups entries by their first query form and retains later
    /// forms for display. Only the first form contributes to ranking.
    pub fn rank_word_frequency(&mut self) {
        for words in self.words.chunk_by_mut(|left, right| {
            left.forms.first().map(|form| &form.form) == right.forms.first().map(|form| &form.form)
        }) {
            words.sort_by_cached_key(|word| {
                let pairs = word
                    .forms
                    .first()
                    .map_or(&[][..], |form| form.matches.as_slice());
                let frequency = pairs
                    .iter()
                    .flat_map(|pair| word.entry.priority_tags(pair.reading))
                    .filter_map(frequency_rank)
                    .min()
                    .unwrap_or(u8::MAX);
                let starred = pairs.iter().any(|pair| pair.high_priority);
                (frequency, !starred, word.entry_id)
            });
        }
    }

    /// Keep exact-surface matches first. Within base matches, prefer entries
    /// with a verb sense licensed by that spelling or reading. Keep frequency
    /// order within each group.
    pub fn prefer_verb_base(&mut self, base: &str) {
        let surface = &self.surface;
        self.words
            .sort_by_key(|word| verb_rank(word, surface, base));
    }

    /// After frequency sorting, only consult Sudachi if verb preference could move an entry.
    pub fn verb_base_to_check(&self) -> Option<&str> {
        let base = self.dictionary_form.as_deref()?;
        (base != self.surface
            && !self
                .words
                .iter()
                .map(|word| verb_rank(word, &self.surface, base))
                .is_sorted())
        .then_some(base)
    }
}

fn verb_rank(word: &WordCandidate, surface: &str, base: &str) -> u8 {
    if word.forms.iter().any(|form| form.form == surface) {
        0
    } else if word
        .forms
        .iter()
        .filter(|form| form.form == base)
        .flat_map(|form| &form.matches)
        .flat_map(|matched| &matched.sense_indices)
        .any(|&index| word.entry.senses[index].pos.iter().any(|pos| verb_pos(pos)))
    {
        1
    } else {
        2
    }
}

fn frequency_rank(tag: &str) -> Option<u8> {
    match tag.as_bytes() {
        [b'n', b'f', tens @ b'0'..=b'9', ones @ b'0'..=b'9'] => {
            Some((tens - b'0') * 10 + (ones - b'0'))
        }
        _ => None,
    }
}

fn verb_pos(pos: &str) -> bool {
    // The pinned JMdict payload uses expanded English POS labels.
    let class = pos.split_once(' ').map_or(pos, |(first, _)| first);
    matches!(
        class,
        "Godan" | "Ichidan" | "Nidan" | "Yodan" | "Kuru" | "suru" | "su"
    ) || matches!(
        pos,
        "auxiliary verb" | "intransitive verb" | "transitive verb" | "verb unspecified"
    ) || pos.starts_with("irregular nu verb")
        || pos.starts_with("irregular ru verb")
}

/// The spellings licensed by a lookup, in matching order.
pub fn query_forms<'a>(
    surface: &'a str,
    dictionary_form: Option<&'a str>,
) -> impl Iterator<Item = Cow<'a, str>> {
    let base = dictionary_form.filter(|base| *base != surface && !base.trim().is_empty());
    let numeral = fullwidth_numeral_form(surface).filter(|form| Some(form.as_str()) != base);
    [
        Some(Cow::Borrowed(surface)),
        base.map(Cow::Borrowed),
        numeral.map(Cow::Owned),
    ]
    .into_iter()
    .flatten()
}

/// JMdict indexes some spellings with full-width digits. Only fold a leading
/// decimal run followed by a suffix and retain the original written surface.
pub fn fullwidth_numeral_form(surface: &str) -> Option<String> {
    let end = surface.find(|ch| !is_decimal_digit(ch))?;
    let digits = &surface[..end];
    if !digits.bytes().any(|byte| byte.is_ascii_digit()) {
        return None;
    }
    let mut form: String = digits
        .chars()
        .map(|ch| {
            if ch.is_ascii_digit() {
                char::from_u32(u32::from(ch) + 0xfee0).expect("full-width decimal digit")
            } else {
                ch
            }
        })
        .collect();
    form.push_str(&surface[end..]);
    Some(form)
}
