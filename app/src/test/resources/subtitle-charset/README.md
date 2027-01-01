# subtitle-charset corpus (Spec 136)

Fixtures for `SubtitleCharsetDetectorTest.charsetCorpusKeepsEveryD5Pass`: hint-less and hinted legacy-charset
subtitle text, each row encoded at test time and expected to decode back to itself.

- `cases.txt`: committed rows. A row starts with
  `#case id=<id> charset=<name> kind=<kind> [hint=<lang>]`; its text runs to the next `#case` line (trailing
  newlines dropped; `\uXXXX` escapes allowed, e.g. `\u200F` RLM). `charset` is a JVM charset name, or `UTF-8-NFD`
  (text NFD-normalised, then UTF-8). `windows-1258` rows are spelled as a legacy file does (a letter cp1258 has
  precomposed stays precomposed, remaining tone marks as combining bytes) and compared NFC. Kinds: `paragraph` (>= 300
  encoded bytes), `short` (known limit: recorded, never asserted), `srt`, `ass`, `bilingual`, `chunk` (a few subtitle lines, no size floor),
  `hinted` (a line only the language hint decodes; asserted).
  Persian and Urdu rows use Arabic ي (cp1256 0xED) for ye: ی (U+06CC) has no cp1256 byte.
- `opus/` (gitignored, local only): OPUS OpenSubtitles v2018 monolingual excerpts, one subtitle line per line,
  `<lang>.txt` for ru uk bg sr mk el he ar fa. OPUS publishes no open licence for this corpus, so it stays off the
  public repo (Spec 136 R1). Fetched 2026-11-28 by streaming
  `https://object.pouta.csc.fi/OPUS-OpenSubtitles/v2018/mono/<lang>.txt.gz` and keeping lines 2001-6000
  (sr: the first 4000 lines with Cyrillic and no Latin letters, from the first 3M lines). The test builds, per
  language, an 80-cue SRT (`real-srt`, plus a KOI8-R copy of ru; ru keeps only lines both charsets encode) and 20 chunks of 8 lines (`real-chunk`).
- `baseline-d5.tsv` / `opus/baseline-d5.tsv`: the pass matrix Spec 134's D5 detector produced (frozen: that
  detector is gone, so later rows have no D5 entry). `baseline-d7.tsv` / `opus/baseline-d7.tsv`: the matrix at
  Spec 136 R2, covering every row. The test writes the current matrix
  to `app/build/subtitle-charset/<group>-matrix.tsv` and fails when a non-short row either baseline passed now
  fails, a D5 row is gone, or the row set differs from baseline-d7.tsv. A new row goes into baseline-d7.tsv from
  that matrix, reviewed first.
