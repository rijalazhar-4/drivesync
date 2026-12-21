use std::collections::HashMap;

pub fn encode_segment(android_name: &str) -> String {
    let chars: Vec<char> = android_name.chars().collect();
    let len = chars.len();
    let mut out = String::with_capacity(android_name.len());
    for (i, &ch) in chars.iter().enumerate() {
        let is_last = i + 1 == len;
        let mapped = match ch {
            '"' => '\u{F022}',
            '*' => '\u{F02A}',
            ':' => '\u{F03A}',
            '<' => '\u{F03C}',
            '>' => '\u{F03E}',
            '?' => '\u{F03F}',
            '|' => '\u{F07C}',
            ' ' if is_last => '\u{F028}',
            '.' if is_last => '\u{F029}',
            other => other,
        };
        out.push(mapped);
    }
    out
}

pub fn decode_segment(windows_name: &str) -> String {
    let mut out = String::with_capacity(windows_name.len());
    for ch in windows_name.chars() {
        let mapped = match ch {
            '\u{F022}' => '"',
            '\u{F02A}' => '*',
            '\u{F03A}' => ':',
            '\u{F03C}' => '<',
            '\u{F03E}' => '>',
            '\u{F03F}' => '?',
            '\u{F07C}' => '|',
            '\u{F028}' => ' ',
            '\u{F029}' => '.',
            other => other,
        };
        out.push(mapped);
    }
    out
}

pub fn disambiguate_dir(raw_names: &[String]) -> HashMap<String, String> {
    let mut sorted: Vec<&String> = raw_names.iter().collect();
    sorted.sort_by(|a, b| a.as_bytes().cmp(b.as_bytes()));

    let mut seen: HashMap<String, usize> = HashMap::new();
    let mut out = HashMap::with_capacity(sorted.len());

    for raw in sorted {
        let mapped = encode_segment(raw);
        let key = mapped.to_lowercase();
        let count = seen.entry(key).and_modify(|c| *c += 1).or_insert(1);
        let win_name = if *count == 1 {
            mapped
        } else {
            let suffix = format!("~ds{}", *count);
            if let Some(dot_idx) = mapped.rfind('.') {
                if dot_idx > 0 {
                    format!("{}{}{}", &mapped[..dot_idx], suffix, &mapped[dot_idx..])
                } else {
                    format!("{mapped}{suffix}")
                }
            } else {
                format!("{mapped}{suffix}")
            }
        };
        out.insert(raw.clone(), win_name);
    }
    out
}

#[derive(Debug, Clone, Default)]
pub struct DirNameTable {
    android_to_win: HashMap<String, String>,
    win_lower_to_android: HashMap<String, String>,
}

impl DirNameTable {
    pub fn from_android_names(raw_names: &[String]) -> Self {
        let android_to_win = disambiguate_dir(raw_names);
        let mut win_lower_to_android = HashMap::with_capacity(android_to_win.len());
        for (a, w) in &android_to_win {
            win_lower_to_android.insert(w.to_lowercase(), a.clone());
        }
        Self {
            android_to_win,
            win_lower_to_android,
        }
    }

    pub fn to_windows(&self, android_name: &str) -> String {
        self.android_to_win
            .get(android_name)
            .cloned()
            .unwrap_or_else(|| encode_segment(android_name))
    }

    pub fn to_android(&self, windows_name: &str) -> String {
        self.win_lower_to_android
            .get(&windows_name.to_lowercase())
            .cloned()
            .unwrap_or_else(|| decode_segment(windows_name))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    #[test]
    fn validates_all_filename_test_vectors() {
        let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../protocol/test-vectors/filenames.json");
        let raw = std::fs::read_to_string(path).unwrap();
        let root: serde_json::Value = serde_json::from_str(&raw).unwrap();

        let pua = root["pua_roundtrip"].as_array().unwrap();
        assert_eq!(pua.len(), 6);
        for c in pua {
            let android = c["android"].as_str().unwrap();
            let windows = c["windows"].as_str().unwrap();
            assert_eq!(encode_segment(android), windows);
            assert_eq!(decode_segment(windows), android);
        }

        let collisions = root["case_collisions"].as_array().unwrap();
        assert_eq!(collisions.len(), 4);
        for c in collisions {
            let name = c["name"].as_str().unwrap();
            let inputs: Vec<String> = c["input_android_names"]
                .as_array()
                .unwrap()
                .iter()
                .map(|x| x.as_str().unwrap().to_string())
                .collect();
            let actual = disambiguate_dir(&inputs);
            let expected = c["expected_mapping"].as_object().unwrap();
            assert_eq!(actual.len(), expected.len(), "{name}");
            for (k, v) in expected {
                assert_eq!(actual.get(k).map(|s| s.as_str()), Some(v.as_str().unwrap()), "{name}: {k}");
            }
        }
    }
}
