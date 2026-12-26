# Phrase Match: dataset-backed phrase cards, paired model comparison, and a sense-level knowledge graph

Research spike for ticket #108, replacing the archived #5–#13 and PR #14. The public
retrieval experiment is reproducible from pinned inputs. The earlier model run is reported
in aggregate to inform the draft policy.

## 0. What was measured, and how to reproduce it

The December 13, 2026 spike used eleven pinned Russian Wiktionary revisions (§2.2) and the
Kaikki Russian JSONL extracted on 2026-10-30 from the English Wiktionary dump of 2026-10-01.
The compressed Kaikki file is 90,794,686 bytes. Its SHA-256 is
`86a781a5685d614efd439e326eed0bf0ad9cda9f67b854f8b6c93212c5345b3e`.

Save the Python blocks in §0 and §2.4 as `rebuild.py` and `experiment.py` in a scratch
directory. Use Python 3.10 or later. Run `python3 -I experiment.py` for the offline tables
and regression checks. To verify the embedded inputs from the artifacts, run:

```bash
curl -fL -O https://kaikki.org/dictionary/Russian/kaikki.org-dictionary-Russian.jsonl.gz
python3 -I rebuild.py kaikki.org-dictionary-Russian.jsonl.gz > public.json
python3 -I experiment.py public.json
```

Kaikki rotates the file at that URL. If its hash differs, use a saved copy of the dated
snapshot. The recipe stops on a mismatch. For an offline rebuild, pass `--revision-cache`
with saved MediaWiki API responses named `H1.api.json` through `H11.api.json`. Both code
paths check each response's revision ID and entry title. The eleven pinned cache
responses and the hash-verified compressed JSONL were used to verify this note.

The recipe emits sense and candidate rows in a deterministic order. Wiktionary locators
identify the revision and numbered translation block. Kaikki locators identify the
snapshot, one-based JSONL line and one-based sense. Candidate rows keep the source reading
annotation when present. The final command checks exact equality with the experiment's
embedded rows before running the metrics.

```python
"""Rebuild the public experiment inputs from the two pinned sources."""
import argparse
import gzip
import hashlib
import json
from pathlib import Path
import re
from urllib.parse import urlencode
from urllib.request import Request, urlopen

PINS = (
    ("бить баклуши", 14177146), ("водить за нос", 13682058),
    ("пудрить мозги", 14420569), ("не в своей тарелке", 13719930),
    ("ни рыба ни мясо", 13138230), ("вешать лапшу на уши", 14425163),
    ("спустя рукава", 15088598), ("как рыба в воде", 15077170),
    ("бить в одну точку", 11883102), ("остаться на бобах", 14243058),
    ("зарубить на носу", 15076312),
)
H4 = "не в своей тарелке"
READINGS = {"чувствовать себя неловко": "s1", "быть в плохом настроении": "s3"}
SNAPSHOT = "86a781a5685d614efd439e326eed0bf0ad9cda9f67b854f8b6c93212c5345b3e"
EXTRA_HEADS = {"запудрить мозги", "гонять луну по небу", "бьёшь баклуши", "водить за носом"}
# The pinned translation parameters use these atoms. A comma or semicolon
# inside an atom (e.g. H5's German template) belongs to that atom.
ATOM = re.compile(r"\[\[[^\[\]]+\]\]|\{\{t\|[^{}]+\}\}|\([^()]*\)|[,;]|[^\[\]{}(),;]+")
CYRILLIC = re.compile(r"[а-яё]", re.I)


def revision(head, revid, cache_path):
    if cache_path and cache_path.exists():
        response = json.loads(cache_path.read_text(encoding="utf-8"))
    else:
        query = urlencode({
            "action": "query", "prop": "revisions", "revids": revid,
            "rvprop": "ids|content", "rvslots": "main",
            "format": "json", "formatversion": 2,
        })
        request = Request("https://ru.wiktionary.org/w/api.php?" + query, headers={
            "User-Agent": "PhraseMatchResearch/1.0 (https://github.com/max402/phrase-match/issues/108)"
        })
        with urlopen(request, timeout=30) as reply:
            response = json.load(reply)
    page, = response["query"]["pages"]
    rev, = page["revisions"]
    if rev["revid"] != revid or page["title"] != head:
        raise ValueError(f"Unexpected revision for {head}: {rev['revid']}")
    return rev["slots"]["main"]["content"]


def terms(value, grouped_readings):
    """Emit (link destination or plain form, annotation) for the pinned syntax."""
    atoms = ATOM.findall(value)
    if "".join(atoms) != value:
        raise ValueError(f"Unsupported translation syntax: {value}")
    terms_in_group, fragments, annotation = [], [], ""
    for atom in [*atoms, ";"]:
        if atom.startswith("[["):
            fragments.append(atom[2:-2].split("|", 1)[0].split("#", 1)[0])
        elif atom.startswith("{{t|"):
            fragments.append(atom[2:-2].split("|")[2])
        elif atom.startswith("(") and CYRILLIC.search(atom):
            annotation = atom[1:-1]
        elif atom in {",", ";"}:
            form = "".join(fragments).strip()
            if form:
                terms_in_group.append((form, annotation))
            fragments, annotation = [], ""
            if atom == ";" or not grouped_readings:
                if grouped_readings and terms_in_group:
                    # Each H4 semicolon group ends with one label applying to all its terms.
                    group_reading = terms_in_group[-1][1]
                    if group_reading not in READINGS:
                        raise ValueError(f"Unknown H4 reading: {group_reading}")
                    yield from ((form, group_reading) for form, _ in terms_in_group)
                else:
                    yield from terms_in_group
                terms_in_group = []
        else:
            fragments.append(atom)


def extract(snapshot, cache):
    with snapshot.open("rb") as source:
        digest = hashlib.sha256()
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != SNAPSHOT:
        raise ValueError("Kaikki snapshot SHA-256 mismatch")

    senses, links = [], []
    for index, (head, revid) in enumerate(PINS, 1):
        path = cache / f"H{index}.api.json" if cache else None
        raw = revision(head, revid, path)
        raw = re.sub(r"<!--.*?-->", "", raw, flags=re.S)
        definitions = raw.split("==== Значение ====", 1)[1].split("\n====", 1)[0]
        count = len(re.findall(r"(?m)^#[ \t]+\S", definitions))
        blocks = re.findall(r"(?m)^\{\{перев-блок\b([\s\S]*?)^\}\}", raw)
        if not blocks or len(blocks) != count:
            raise ValueError(f"Translation block / definition mismatch for revision {revid}")
        for number, body in enumerate(blocks, 1):
            locator = f"ruwiktionary:{revid}#Перевод/block{number}"
            sense_ids = ("s1", "s2", "s3") if head == H4 else (f"s{number}",)
            senses.extend((head, sid, locator) for sid in sense_ids)
            for lang, value in re.findall(r"(?m)^\|(de|en)=([^\n]*)$", body):
                for form, annotation in terms(value, head == H4):
                    sid = READINGS[annotation] if head == H4 else f"s{number}"
                    links.append((head, sid, lang, form, locator, annotation))

    heads = {head for head, _ in PINS} | EXTRA_HEADS
    total = with_translations = 0
    with gzip.open(snapshot, "rt", encoding="utf-8") as source:
        for line_number, line in enumerate(source, 1):
            entry = json.loads(line)
            total += 1
            with_translations += "translations" in entry
            head = entry["word"]
            if head not in heads or entry["lang_code"] != "ru":
                continue
            for number, sense in enumerate(entry["senses"], 1):
                sid = f"s{number}"
                locator = f"kaikki:2026-10-30#line{line_number}/sense{number}"
                senses.append((head, sid, locator))
                for _, target in sense.get("links", []):
                    links.append((head, sid, "en", target, locator, ""))
    if (total, with_translations) != (443260, 0):
        raise ValueError("Unexpected Kaikki snapshot structure")
    return {"senses": sorted(senses), "links": sorted(links)}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("--revision-cache", type=Path, help="directory with saved H1.api.json … H11.api.json")
    args = parser.parse_args()
    print(json.dumps(extract(args.snapshot, args.revision_cache), ensure_ascii=False))
```

## 1. Dataset sources

Two public datasets were selected and exercised. A third, LIdioms, was considered and not
selected; the reason is recorded for honesty.

### 1.1 Russian Wiktionary (ruwiktionary.org) — the edition DBnary materializes (primary tested source)

- **Publisher / provenance.** Wikimedia's Russian Wiktionary provided the pinned
  wikitext revisions used in this spike. DBnary covers selected Wiktionary editions,
  including Russian. Its core translation assertions link to lexical entries.
  Disambiguated sense links are in the enhancement files. DBnary RDF is background
  lineage for this spike. [DBnary dataset documentation](https://kaiko.getalp.org/about-dbnary/dataset/) ·
  [Gilles Sérasset, *DBnary: Wiktionary as a Lemon-based multilingual lexical resource in RDF* (2015)](https://doi.org/10.3233/SW-140147)
- **License / terms.** Wikimedia / Wiktionary **CC BY-SA 4.0**; redistribution requires
  attribution and share-alike.
- **Languages.** The Russian edition describes Russian; its translation blocks enumerate
  counterparts in named target languages — here `de` and `en` parameters.
- **Sense-level cross-language support: yes, structurally.** Each sense's translation
  block is a separate `{{перев-блок}}` occurrence (водить за нос has two, one per sense).
  Caveat found while pinning: some blocks (e.g. не в своей тарелке) attach one block to a
  single multi-reading definition line and disambiguate readings only with parenthesized
  Russian annotations — sense-level *data* that still needs a human to split.
- **What it contributes for Russian *idioms*.** Cross-language links exist but are
  **sparse and strongly asymmetric toward English** (§2.5): over the cohort the pinned
  revisions carry **8 German counterpart rows over 4 expressions** and **24 English rows
  over 6 expressions**. H1 also attests the reordered form `баклуши бить`. None of the
  three §2.2 probes is resolved as a sourced alias in this experiment.

### 1.2 kaikki.org (Wiktextract) Russian extract (tested second public dataset)

- **Publisher / provenance.** kaikki.org / Wiktextract (Tatu Ylonen et al.). Snapshot
  pinned by the page's own statement — "extracted on 2026-10-30 from the enwiktionary
  dump dated 2026-10-01" — plus the file hash in §0. Updated weekly; cite *Wiktextract:
  Wiktionary as Machine-Readable Structured Data* (LREC 2022).
- **License / terms.** **CC BY-SA 4.0** (Wiktionary license).
- **Languages.** The *corpus* covers hundreds of languages; *this file* (the Russian
  dictionary extract) covers Russian-keyed entries only — measured **443,260** lines. Of
  the 11 cohort expressions the Russian edition documents, **9** appear in kaikki's
  Russian file; `остаться на бобах` and `зарубить на носу` are **absent from it**
  (cross-source disagreement). The variant probe `запудрить мозги`, outside the 12,
  is present as a separate Kaikki headword with three English gloss links.
- **Cross-language links.** Each processed entry carries `senses` with English glosses;
  the measured fact is that **0 of 443,260** lines carry a `translations` field (full
  scan, §0): kaikki's processed JSONL drops interlingual translation tables. What the
  Russian file *does* carry is Russian-keyed **English-edition entries** for these
  idioms, whose senses list English counterpart **`links`** (e.g. бить баклуши →
  "twiddle one's thumbs"; как рыба в воде → "like a duck takes to water"). Those rows are
  sense-level, source-attributed RU→EN candidates and form the sourced layer of §2.3.
  kaikki supplies **no German** counterpart rows.
- **Aliases.** Accent-marked forms and romanizations are common. Kaikki lists
  `пу́дрить мозги́` on the perfective entry. The experiment preserves accents and
  uses the exact perfective headword for the probe.

### 1.3 LIdioms — considered, not selected

LIdioms (a curated multilingual idiom database) is a natural candidate for idiom
counterparts, but within this spike I could not obtain or confirm a Russian-facing slice to
run the same holdout experiment on (its resource was not reachable here, and I did not
verify its Russian source coverage). It is therefore **not selected** rather than rejected
on evidence, and is left as a candidate for a future German/English→Russian direction.
Choosing ruwiktionary + kaikki (both Russian-sourced, both actually exercised) satisfies
the "up to two usable sources" task.

**Dataset headline.** For Russian idioms the public lexical web gives Russian
**expressions and senses** reliably, but gives **cross-language counterparts** only
sparsely and mostly toward English: German counterpart rows exist only in the Russian
edition (4 of 12 cohort expressions), English ones in the Russian edition (6 of 12) plus
kaikki's English-edition link rows (raising English candidate coverage to 10 of 12). The
counterpart — the thing a card actually needs — is the scarce artifact, and German is the
scarce direction.

## 2. Deterministic retrieval pipeline

### 2.1 Normalization

The pipeline reuses the semantics of `PhraseNormalization.normalize` (`backend/.../Normalization.kt`):
Unicode NFC → collapse each run of Unicode `White_Space` to one U+0020 → trim the ASCII
spaces that collapsing leaves at the ends → lowercase with `Locale.ROOT` → NFC again. The
final NFC makes it idempotent. Punctuation, accents, and the Russian **е/ё** distinction
survive; case and incidental whitespace do not. The control-character rule
(`hasControlCharacter`, category `Cc`, includes U+0085 NEL) and the code-point length rule
are the other two shared text invariants.

Worked example (also asserted in the runnable check): `  ЁЖ В ТУМАНЕ  ` normalizes to
`ёж в тумане`; spelling it with **е** (`еж в тумане`) yields a **different** key, because
е/ё is preserved. The archived Python `lookup.py` folded ё→е and lemmatized
(`common.normalize`); today's app deliberately does neither, so an inflected or ё-substituted
query that the old fuzzy matcher would have caught now keys elsewhere. The variant
probes in §2.2 exercise this limit.

### 2.2 Holdout cohort

Twelve distinct public or author-original Russian expressions, all **outside** the two app
seed cards (`Закручивание гаек`, `копаться в грязном белье`). None appear in the seed store.
Each row cites the artifact the candidate data was read from: `ru <oldid>` =
ruwiktionary pinned revision; `kaikki` = the 2026-10-30 snapshot (§0).

| ID | Expression | Property under test | Evidence (pinned) |
|----|-----------|---------------------|--------------------|
| H1 | бить баклуши | clean hit both languages; the literal `Bakluschen schlagen` (author-proposed calque) is a false friend | ru 14177146 · kaikki ✓ |
| H2 | водить за нос | **ambiguous**: two declared senses; only s1 (deceive) has DE+EN links; s2 (Psk. "командовать в семье") has none | ru 13682058 · kaikki ✓ (s1) |
| H3 | пудрить мозги | **false friend** (`powder the brains` / `das Gehirn pudern`); Kaikki English gloss links only `deceive`/`mislead`/`bullshit` | ru 14420569 · kaikki ✓ |
| H4 | не в своей тарелке | one Wiktionary line with three readings (two with annotated English links); Kaikki lists two senses. EN only | ru 13719930 · kaikki ✓ (2 senses) |
| H5 | ни рыба ни мясо | hit in **both** languages; same sense listed by both sources → a cross-source duplicate the dedup key must collapse | ru 13138230 · kaikki ✓ |
| H6 | вешать лапшу на уши | hit in both languages (`Bären aufbinden`, `pull the wool over …`); the tempting calque `Nudeln an die Ohren hängen` is linked by **no** source — warnings must be authored | ru 14425163 · kaikki ✓ |
| H7 | спустя рукава | unlinked in the ru edition; kaikki EN links only (`carelessly`, `anyhow` — descriptive) | ru 15088598 · kaikki ✓ |
| H8 | как рыба в воде | unlinked in the ru edition; kaikki gives the idiom `like a duck takes to water` | ru 15077170 · kaikki ✓ |
| H9 | бить в одну точку | unlinked in the ru edition; kaikki gives `hammer away` | ru 11883102 · kaikki ✓ |
| H10 | остаться на бобах | EN link only (`go on the rocks`); **absent from kaikki's Russian file** (cross-source disagreement) | ru 14243058 · kaikki ✗ |
| H11 | зарубить на носу | ru page exists but is unlinked; also **absent from kaikki** — a true miss despite the idiom being real (calque `auf die Nase ritzen` is the trap) | ru 15076312 · kaikki ✗ |
| H12 | гонять луну по небу | author-original coinage, absent from the pinned input set | absent everywhere |

Three extra inputs are reported as **variant probes** outside the cohort:
`бьёшь баклуши` (inflected), `водить за носом` (case variant), and `запудрить мозги`
(perfective). The first two miss. The last resolves to its own Kaikki entry and
carries three descriptive English links.

H4's one Wiktionary definition line contains three readings. The annotation
`чувствовать себя неловко` maps its three links to **s1** (unease), and
`быть в плохом настроении` maps its two links to **s3** (low mood). Each label ends a
semicolon-delimited group and applies to all links in that group. The line also describes
**s2** (out of place), for which it has no annotated link. Kaikki's first sense maps
to s1 and its second to s2. The canonical mapping is editorial and preserves the
original source locators, so both dataset arms report H4 as ambiguous when English links
surface.

### 2.3 Three lookup arms

- `exact` uses normalized keys from the two curated seed cards.
- `dataset_exact` resolves normalized Russian headwords in the pinned Wiktionary revisions
  and projects outbound German and English links from their declared senses.
- `dataset_sourced` also resolves exact Kaikki headwords and projects their English
  sense links. The alias map for the declared cohort and probes is empty.

Candidates deduplicate by `(sourceSenseId, targetLanguage, normalizedTargetForm)`.
Each result retains display text, review status and every evidence locator for its key.
Different source senses keep separate candidates. **Coverage** is the number of inputs with
public candidates, including ambiguous results and candidates later rejected. **Ambiguous**
counts covered inputs with multiple canonical senses. The accepted-equivalent selector
keeps only idiom-equivalent candidates. The experiment counts how many inputs have
at least one such candidate.

Verdicts record judgments for the specific source reading and target form. In H2,
the experiment evaluates the link destinations `muck about` and `muck around`, whose
intransitive readings describe fooling about or wasting time. The Wiktionary labels
suggest forms with an object, but the extracted forms are rejected for H2's deception
sense. [Cambridge Learner's Dictionary](https://dictionary.cambridge.org/dictionary/learner-english/muck-about-around)

The H4 link `under the weather` describes illness. H8's duck simile suggests naturally
taking to an activity, whereas the pinned Russian reading describes feeling at ease.
Both are rejected for the readings in this experiment. H10's `go on the rocks` stays
unreviewed pending evidence that it fits ordinary contexts of coming away empty-handed.
[Cambridge on illness](https://dictionary.cambridge.org/dictionary/english/under-the-weather) ·
[Cambridge on taking to something](https://dictionary.cambridge.org/dictionary/english/take-to-like-a-duck-to-water)

### 2.4 Runnable check

`experiment.py` runs offline and optionally checks the rebuilt JSON from §0. It executes
both worked lookups in §4 and tests public evidence merging, distinct senses, public
misses and rejection at the shared accepted-equivalent selector. Each synthetic calque
is injected into a separate test that exercises the same resolver and projection.

```python
"""Offline retrieval and worked comparison for ticket #108."""
from collections import Counter, defaultdict
from dataclasses import dataclass
import json
import re
import sys
import unicodedata

_WS = "".join(map(chr, [0x09,0x0a,0x0b,0x0c,0x0d,0x20,0x85,0xa0,0x1680,
    0x2000,0x2001,0x2002,0x2003,0x2004,0x2005,0x2006,0x2007,0x2008,0x2009,
    0x200a,0x2028,0x2029,0x202f,0x205f,0x3000]))   # Unicode White_Space property
def normalize(value):                              # PhraseNormalization.normalize semantics
    s = unicodedata.normalize("NFC", value)
    s = re.sub("["+_WS+"]+", " ", s).strip(" ")
    return unicodedata.normalize("NFC", s.lower())

HOLDOUTS = ["бить баклуши","водить за нос","пудрить мозги","не в своей тарелке",
 "ни рыба ни мясо","вешать лапшу на уши","спустя рукава","как рыба в воде",
 "бить в одну точку","остаться на бобах","зарубить на носу","гонять луну по небу"]

PUBLIC = json.loads(r"""
{
  "senses": [
    ["бить баклуши", "s1", "kaikki:2026-10-30#line15948/sense1"],
    ["бить баклуши", "s1", "ruwiktionary:14177146#Перевод/block1"],
    ["бить в одну точку", "s1", "kaikki:2026-10-30#line424682/sense1"],
    ["бить в одну точку", "s1", "ruwiktionary:11883102#Перевод/block1"],
    ["вешать лапшу на уши", "s1", "kaikki:2026-10-30#line429022/sense1"],
    ["вешать лапшу на уши", "s1", "ruwiktionary:14425163#Перевод/block1"],
    ["водить за нос", "s1", "kaikki:2026-10-30#line438388/sense1"],
    ["водить за нос", "s1", "ruwiktionary:13682058#Перевод/block1"],
    ["водить за нос", "s2", "ruwiktionary:13682058#Перевод/block2"],
    ["запудрить мозги", "s1", "kaikki:2026-10-30#line440245/sense1"],
    ["зарубить на носу", "s1", "ruwiktionary:15076312#Перевод/block1"],
    ["как рыба в воде", "s1", "kaikki:2026-10-30#line424770/sense1"],
    ["как рыба в воде", "s1", "ruwiktionary:15077170#Перевод/block1"],
    ["не в своей тарелке", "s1", "kaikki:2026-10-30#line21645/sense1"],
    ["не в своей тарелке", "s1", "ruwiktionary:13719930#Перевод/block1"],
    ["не в своей тарелке", "s2", "kaikki:2026-10-30#line21645/sense2"],
    ["не в своей тарелке", "s2", "ruwiktionary:13719930#Перевод/block1"],
    ["не в своей тарелке", "s3", "ruwiktionary:13719930#Перевод/block1"],
    ["ни рыба ни мясо", "s1", "kaikki:2026-10-30#line36449/sense1"],
    ["ни рыба ни мясо", "s1", "ruwiktionary:13138230#Перевод/block1"],
    ["остаться на бобах", "s1", "ruwiktionary:14243058#Перевод/block1"],
    ["пудрить мозги", "s1", "kaikki:2026-10-30#line440244/sense1"],
    ["пудрить мозги", "s1", "ruwiktionary:14420569#Перевод/block1"],
    ["спустя рукава", "s1", "kaikki:2026-10-30#line354870/sense1"],
    ["спустя рукава", "s1", "ruwiktionary:15088598#Перевод/block1"]
  ],
  "links": [
    ["бить баклуши", "s1", "de", "blaumachen", "ruwiktionary:14177146#Перевод/block1", ""],
    ["бить баклуши", "s1", "de", "eine ruhige Kugel schieben", "ruwiktionary:14177146#Перевод/block1", ""],
    ["бить баклуши", "s1", "en", "dawdle", "ruwiktionary:14177146#Перевод/block1", ""],
    ["бить баклуши", "s1", "en", "fool around", "ruwiktionary:14177146#Перевод/block1", ""],
    ["бить баклуши", "s1", "en", "fool away", "ruwiktionary:14177146#Перевод/block1", ""],
    ["бить баклуши", "s1", "en", "fritter away one's time", "ruwiktionary:14177146#Перевод/block1", ""],
    ["бить баклуши", "s1", "en", "goof around", "ruwiktionary:14177146#Перевод/block1", ""],
    ["бить баклуши", "s1", "en", "goof off", "ruwiktionary:14177146#Перевод/block1", ""],
    ["бить баклуши", "s1", "en", "idle", "ruwiktionary:14177146#Перевод/block1", ""],
    ["бить баклуши", "s1", "en", "loiter", "kaikki:2026-10-30#line15948/sense1", ""],
    ["бить баклуши", "s1", "en", "twiddle one's thumbs", "kaikki:2026-10-30#line15948/sense1", ""],
    ["бить в одну точку", "s1", "en", "hammer away", "kaikki:2026-10-30#line424682/sense1", ""],
    ["вешать лапшу на уши", "s1", "de", "Sand in die Augen streuen", "ruwiktionary:14425163#Перевод/block1", "сыпать песок в глаза"],
    ["вешать лапшу на уши", "s1", "de", "belügen", "ruwiktionary:14425163#Перевод/block1", "лгать"],
    ["вешать лапшу на уши", "s1", "de", "jemandem einen Bären aufbinden", "ruwiktionary:14425163#Перевод/block1", "привязать кому-то медведя - обмануть"],
    ["вешать лапшу на уши", "s1", "en", "deceive", "kaikki:2026-10-30#line429022/sense1", ""],
    ["вешать лапшу на уши", "s1", "en", "to bamboozle", "ruwiktionary:14425163#Перевод/block1", ""],
    ["вешать лапшу на уши", "s1", "en", "to feed someone a line", "ruwiktionary:14425163#Перевод/block1", "разг."],
    ["вешать лапшу на уши", "s1", "en", "to hoodwink", "ruwiktionary:14425163#Перевод/block1", ""],
    ["вешать лапшу на уши", "s1", "en", "to pull the wool over someone's eyes", "ruwiktionary:14425163#Перевод/block1", ""],
    ["водить за нос", "s1", "de", "an der Nase herumführen", "ruwiktionary:13682058#Перевод/block1", ""],
    ["водить за нос", "s1", "en", "fool", "ruwiktionary:13682058#Перевод/block1", ""],
    ["водить за нос", "s1", "en", "lead by the nose", "kaikki:2026-10-30#line438388/sense1", ""],
    ["водить за нос", "s1", "en", "lead one down the garden path", "ruwiktionary:13682058#Перевод/block1", ""],
    ["водить за нос", "s1", "en", "muck about", "ruwiktionary:13682058#Перевод/block1", ""],
    ["водить за нос", "s1", "en", "muck around", "ruwiktionary:13682058#Перевод/block1", ""],
    ["запудрить мозги", "s1", "en", "bullshit", "kaikki:2026-10-30#line440245/sense1", ""],
    ["запудрить мозги", "s1", "en", "deceive", "kaikki:2026-10-30#line440245/sense1", ""],
    ["запудрить мозги", "s1", "en", "mislead", "kaikki:2026-10-30#line440245/sense1", ""],
    ["как рыба в воде", "s1", "en", "like a duck takes to water", "kaikki:2026-10-30#line424770/sense1", ""],
    ["не в своей тарелке", "s1", "en", "to be ill at ease", "ruwiktionary:13719930#Перевод/block1", "чувствовать себя неловко"],
    ["не в своей тарелке", "s1", "en", "to feel uncomfortable", "ruwiktionary:13719930#Перевод/block1", "чувствовать себя неловко"],
    ["не в своей тарелке", "s1", "en", "to feel uneasy", "ruwiktionary:13719930#Перевод/block1", "чувствовать себя неловко"],
    ["не в своей тарелке", "s1", "en", "uncomfortable", "kaikki:2026-10-30#line21645/sense1", ""],
    ["не в своей тарелке", "s1", "en", "under the weather", "kaikki:2026-10-30#line21645/sense1", ""],
    ["не в своей тарелке", "s2", "en", "out of place", "kaikki:2026-10-30#line21645/sense2", ""],
    ["не в своей тарелке", "s3", "en", "to be (down) in the dumps", "ruwiktionary:13719930#Перевод/block1", "быть в плохом настроении"],
    ["не в своей тарелке", "s3", "en", "to be not quite oneself", "ruwiktionary:13719930#Перевод/block1", "быть в плохом настроении"],
    ["ни рыба ни мясо", "s1", "de", "nicht Fisch, nicht Fleisch", "ruwiktionary:13138230#Перевод/block1", ""],
    ["ни рыба ни мясо", "s1", "de", "weder Fisch noch Fleisch", "ruwiktionary:13138230#Перевод/block1", ""],
    ["ни рыба ни мясо", "s1", "en", "neither fish nor flesh", "ruwiktionary:13138230#Перевод/block1", ""],
    ["ни рыба ни мясо", "s1", "en", "neither fish nor flesh nor good red herring", "ruwiktionary:13138230#Перевод/block1", ""],
    ["ни рыба ни мясо", "s1", "en", "neither fish nor fowl", "kaikki:2026-10-30#line36449/sense1", ""],
    ["ни рыба ни мясо", "s1", "en", "neither fish nor fowl", "ruwiktionary:13138230#Перевод/block1", ""],
    ["остаться на бобах", "s1", "en", "go on the rocks", "ruwiktionary:14243058#Перевод/block1", ""],
    ["пудрить мозги", "s1", "en", "bullshit", "kaikki:2026-10-30#line440244/sense1", ""],
    ["пудрить мозги", "s1", "en", "deceive", "kaikki:2026-10-30#line440244/sense1", ""],
    ["пудрить мозги", "s1", "en", "mislead", "kaikki:2026-10-30#line440244/sense1", ""],
    ["спустя рукава", "s1", "en", "anyhow", "kaikki:2026-10-30#line354870/sense1", ""],
    ["спустя рукава", "s1", "en", "carelessly", "kaikki:2026-10-30#line354870/sense1", ""]
  ]
}
""")


# Review decisions are scoped to a canonical source sense and target language.
IDIOM = "idiom-equivalent"
DESCRIPTIVE = "descriptive-only"
REJECTED = "rejected"
UNREVIEWED = "unreviewed"
VERDICTS = {}


def record_review(sid, lang, status, *forms):
    for form in forms:
        key = (sid, lang, normalize(form))
        assert key not in VERDICTS, key
        VERDICTS[key] = status


record_review("бить баклуши#s1", "de", IDIOM, "blaumachen", "eine ruhige Kugel schieben")
record_review("бить баклуши#s1", "en", IDIOM, "fool away", "fool around", "goof around",
              "goof off", "fritter away one's time", "twiddle one's thumbs")
record_review("бить баклуши#s1", "en", DESCRIPTIVE, "dawdle", "idle", "loiter")
record_review("водить за нос#s1", "de", IDIOM, "an der Nase herumführen")
record_review("водить за нос#s1", "en", IDIOM, "lead by the nose", "lead one down the garden path")
record_review("водить за нос#s1", "en", DESCRIPTIVE, "fool")
record_review("водить за нос#s1", "en", REJECTED, "muck about", "muck around")
record_review("пудрить мозги#s1", "en", DESCRIPTIVE, "bullshit", "deceive", "mislead")
record_review("запудрить мозги#s1", "en", DESCRIPTIVE, "bullshit", "deceive", "mislead")
record_review("не в своей тарелке#s1", "en", IDIOM, "to be ill at ease")
record_review("не в своей тарелке#s1", "en", DESCRIPTIVE,
              "to feel uncomfortable", "to feel uneasy", "uncomfortable")
record_review("не в своей тарелке#s1", "en", REJECTED, "under the weather")
record_review("не в своей тарелке#s2", "en", DESCRIPTIVE, "out of place")
record_review("не в своей тарелке#s3", "en", IDIOM, "to be (down) in the dumps")
record_review("не в своей тарелке#s3", "en", DESCRIPTIVE, "to be not quite oneself")
record_review("ни рыба ни мясо#s1", "de", IDIOM, "nicht Fisch, nicht Fleisch", "weder Fisch noch Fleisch")
record_review("ни рыба ни мясо#s1", "en", IDIOM, "neither fish nor flesh",
              "neither fish nor flesh nor good red herring", "neither fish nor fowl")
record_review("вешать лапшу на уши#s1", "de", IDIOM,
              "Sand in die Augen streuen", "jemandem einen Bären aufbinden")
record_review("вешать лапшу на уши#s1", "de", DESCRIPTIVE, "belügen")
record_review("вешать лапшу на уши#s1", "en", IDIOM,
              "to feed someone a line", "to pull the wool over someone's eyes")
record_review("вешать лапшу на уши#s1", "en", DESCRIPTIVE, "deceive", "to bamboozle", "to hoodwink")
record_review("спустя рукава#s1", "en", DESCRIPTIVE, "anyhow", "carelessly")
record_review("как рыба в воде#s1", "en", REJECTED, "like a duck takes to water")
record_review("бить в одну точку#s1", "en", IDIOM, "hammer away")
record_review("остаться на бобах#s1", "en", UNREVIEWED, "go on the rocks")

SYNTHETIC_CALQUES = (
    ("бить баклуши", "de", "Bakluschen schlagen"),
    ("пудрить мозги", "de", "das Gehirn pudern"),
    ("пудрить мозги", "en", "powder the brains"),
)
for head, lang, calque in SYNTHETIC_CALQUES:
    record_review(f"{head}#s1", lang, REJECTED, calque)


@dataclass(frozen=True)
class Candidate:
    key: tuple[str, str, str]  # sourceSenseId, targetLanguage, normalizedTargetForm
    display_text: str
    status: str
    evidence_locators: set[str]


# Keep this metric scoped to the declared cohort and probes. H1's attested
# word-order variant is relevant beyond these probes (see §1.1).
ALIASES = {}
EXACT_STORE = {"закручивание гаек", "копаться в грязном белье"}
SOURCES = {"dataset_exact": ("ruwiktionary:",),
           "dataset_sourced": ("ruwiktionary:", "kaikki:")}
PROBES = ["бьёшь баклуши", "водить за носом", "запудрить мозги"]


def resolve(key, sources, senses):
    key = ALIASES.get(key, key) if sources == SOURCES["dataset_sourced"] else key
    return {f"{head}#{sid}" for head, sid, locator in senses
            if locator.startswith(sources) and normalize(head) == key}


def project(senses, lang, sources, links):
    candidates = {}
    duplicates = 0
    for head, sid, target_lang, form, locator, _ in links:
        source_id = f"{head}#{sid}"
        if source_id not in senses or lang != target_lang or not locator.startswith(sources):
            continue
        key = (source_id, lang, normalize(form))
        candidate = candidates.get(key)
        if candidate is None:
            candidate = Candidate(key, form, VERDICTS.get(key, UNREVIEWED), set())
            candidates[key] = candidate
        else:
            duplicates += 1
        candidate.evidence_locators.add(locator)
    outcome = "miss" if not candidates else "ambiguous" if len(senses) > 1 else "hit"
    return outcome, list(candidates.values()), duplicates


def accepted_equivalents(candidates):
    return [candidate for candidate in candidates if candidate.status == IDIOM]


def lookup(text, strategy, lang):
    key = normalize(text)
    if strategy == "exact":
        return ("hit" if key in EXACT_STORE else "miss"), [], 0
    sources = SOURCES[strategy]
    return project(resolve(key, sources, PUBLIC["senses"]), lang, sources, PUBLIC["links"])


def run(inputs):
    for strategy in ("exact", *SOURCES):
        for lang in ("de", "en"):
            outcomes, reviews = Counter(), Counter()
            accepted_inputs = duplicates = 0
            for text in inputs:
                outcome, candidates, merged = lookup(text, strategy, lang)
                outcomes[outcome] += 1
                reviews.update(candidate.status for candidate in candidates)
                accepted_inputs += bool(accepted_equivalents(candidates))
                duplicates += merged
            columns = (strategy, lang, len(inputs), outcomes["hit"] + outcomes["ambiguous"],
                       outcomes["ambiguous"], sum(reviews.values()), reviews[IDIOM],
                       reviews[DESCRIPTIVE], reviews[REJECTED], reviews[UNREVIEWED],
                       duplicates, accepted_inputs)
            print("| " + " | ".join(map(str, columns)) + " |")


def outcomes_table():
    for text in HOLDOUTS:
        results = [lookup(text, "dataset_sourced", lang)[0] for lang in ("de", "en")]
        print("| " + " | ".join([text, *results]) + " |")


def assertions():
    assert normalize("  ЁЖ В ТУМАНЕ  ") == "ёж в тумане"
    assert normalize("еж в тумане") != normalize("ёж в тумане")
    assert lookup("Закручивание гаек", "exact", "de")[0] == "hit"
    assert all(lookup(text, "exact", "de")[0] == "miss" for text in HOLDOUTS)
    public = SOURCES["dataset_sourced"]
    assert resolve("водить за нос", public, PUBLIC["senses"]) == {"водить за нос#s1", "водить за нос#s2"}
    assert lookup("водить за нос", "dataset_sourced", "de")[0] == "ambiguous"
    assert resolve("не в своей тарелке", SOURCES["dataset_exact"], PUBLIC["senses"]) == {
        "не в своей тарелке#s1", "не в своей тарелке#s2", "не в своей тарелке#s3",
    }
    assert lookup("пудрить мозги", "dataset_sourced", "de") == ("miss", [], 0)
    assert lookup("гонять луну по небу", "dataset_sourced", "en") == ("miss", [], 0)
    assert lookup("blaumachen", "dataset_sourced", "de") == ("miss", [], 0)
    assert lookup("запудрить мозги", "dataset_sourced", "en")[0] == "hit"

    _, candidates, duplicates = lookup("ни рыба ни мясо", "dataset_sourced", "en")
    key = ("ни рыба ни мясо#s1", "en", "neither fish nor fowl")
    assert duplicates == 1
    assert [c for c in candidates if c.key == key] == [
        Candidate(key, "neither fish nor fowl", IDIOM,
                  {"ruwiktionary:13138230#Перевод/block1", "kaikki:2026-10-30#line36449/sense1"}),
    ]

    _, candidates, _ = lookup("водить за нос", "dataset_sourced", "en")
    assert {c.display_text for c in candidates if c.status == REJECTED} == {"muck about", "muck around"}
    assert ("водить за нос#s2", "en", "muck about") not in VERDICTS

    synthetic = ("synthetic:",)
    loc = "synthetic:two-sense"
    senses = [("_probe", sid, loc) for sid in ("s1", "s2")]
    links = [("_probe", sid, "de", text, loc, "")
             for sid, text in (("s1", "Test machen"), ("s1", "TEST MACHEN"), ("s2", "Test machen"))]
    _, candidates, duplicates = project(resolve("_probe", synthetic, senses), "de", synthetic, links)
    assert duplicates == 1 and {c.key for c in candidates} == {
        ("_probe#s1", "de", "test machen"), ("_probe#s2", "de", "test machen"),
    }
    assert all(c.status == UNREVIEWED for c in candidates)

    for head, lang, calque in SYNTHETIC_CALQUES:
        loc = "synthetic:author-calque"
        key = (f"{head}#s1", lang, normalize(calque))
        sources = public + synthetic
        senses = resolve(head, sources, [*PUBLIC["senses"], (head, "s1", loc)])
        outcome, candidates, _ = project(
            senses, lang, sources, [*PUBLIC["links"], (head, "s1", lang, calque, loc, "")]
        )
        assert outcome == "hit"
        assert [c for c in candidates if c.key == key] == [Candidate(key, calque, REJECTED, {loc})]
        equivalents = accepted_equivalents(candidates)
        assert all(c.key != key for c in equivalents)
        if head == "бить баклуши":
            assert {c.display_text for c in equivalents} == {"blaumachen", "eine ruhige Kugel schieben"}
        else:
            assert equivalents == []
    print("Assertions passed: normalization, ambiguity, misses, sense-aware evidence merge, rejection and projection.")


@dataclass(frozen=True)
class Counterpart:
    source_sense: str
    target_sense: str
    direction: str
    display_text: str
    evidence: tuple[str, ...]
    status: str
    rank: int | None
    kind: str


def worked_comparison():
    source = "бить баклуши#s1"
    r = "ruwiktionary:14177146#Перевод/block1"
    k = "kaikki:2026-10-30#line15948/sense1"
    edit = "editorial:worked-example"
    flat = [
        Counterpart(source, "de:blaumachen#s1", "ru→de", "blaumachen",
                    (r,), "accepted", 1, "variant"),
        Counterpart(source, "de:eine ruhige Kugel schieben#s1", "ru→de", "eine ruhige Kugel schieben",
                    (r,), "accepted", 2, "variant"),
        Counterpart(source, "en:fool around#s1", "ru→en", "fool around",
                    (r,), "unreviewed", None, "variant"),
        Counterpart(source, "en:twiddle one's thumbs#s1", "ru→en", "twiddle one's thumbs",
                    (k,), "unreviewed", None, "variant"),
        Counterpart(source, "de:Bakluschen schlagen#literal", "ru→de", "Bakluschen schlagen",
                    (edit,), "accepted", None, "warning"),
        Counterpart("de:blaumachen#s1", "en:twiddle one's thumbs#s1", "de→en", "twiddle one's thumbs",
                    (edit,), "unreviewed", None, "variant"),
    ]
    edges = defaultdict(list)
    for record in flat:
        edges[record.source_sense].append(record)

    linked = {lang: lookup("бить баклуши", "dataset_sourced", lang)[1] for lang in ("de", "en")}
    for record in flat:
        if record.evidence != (edit,):
            lang = record.direction.split("→")[1]
            found, = [c for c in linked[lang] if c.display_text == record.display_text]
            assert set(record.evidence) == found.evidence_locators

    for start in (source, "de:blaumachen#s1"):
        flat_outbound = [record for record in flat if record.source_sense == start]
        graph_outbound = edges[start]
        assert flat_outbound == graph_outbound
        for record in graph_outbound:
            print("| " + " | ".join(map(str, (record.source_sense, record.target_sense,
                  record.direction, record.display_text, ", ".join(record.evidence),
                  record.status, record.rank or "—", record.kind))) + " |")
    direct = edges[source]
    assert [r.display_text for r in sorted(
        (r for r in direct if r.kind == "variant" and r.status == "accepted"),
        key=lambda r: r.rank)] == ["blaumachen", "eine ruhige Kugel schieben"]
    assert {r.display_text for r in direct if r.direction == "ru→en"} == {
        "fool around", "twiddle one's thumbs",
    }
    assert len(edges["de:blaumachen#s1"]) == 1 and len(direct) == 5


if __name__ == "__main__":
    if len(sys.argv) > 2:
        raise SystemExit("usage: python3 -I experiment.py [public.json]")
    if len(sys.argv) == 2:
        with open(sys.argv[1], encoding="utf-8") as source:
            assert json.load(source) == PUBLIC, "Rebuilt public rows differ from embedded inputs"
        print("Rebuilt public inputs match the embedded rows.")
    print("HOLDOUTS")
    run(HOLDOUTS)
    print("VARIANT PROBES")
    run(PROBES)
    print("PUBLIC OUTCOMES")
    outcomes_table()
    assertions()
    print("WORKED OUTBOUND RECORDS (flat == graph)")
    worked_comparison()
```

### 2.5 Results

**12 holdouts**

| strategy | target | inputs | coverage | ambiguous | candidates | idiom-equivalent | descriptive-only | rejected | unreviewed | duplicates merged | inputs with accepted idioms |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| exact | de | 12 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| exact | en | 12 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| dataset_exact | de | 12 | 4 | 1 | 8 | 7 | 1 | 0 | 0 | 0 | 4 |
| dataset_exact | en | 12 | 6 | 2 | 24 | 13 | 8 | 2 | 1 | 0 | 5 |
| dataset_sourced | de | 12 | 4 | 1 | 8 | 7 | 1 | 0 | 0 | 0 | 4 |
| dataset_sourced | en | 12 | 10 | 2 | 38 | 16 | 17 | 4 | 1 | 1 | 6 |

**3 variant probes**

| strategy | target | inputs | coverage | ambiguous | candidates | idiom-equivalent | descriptive-only | rejected | unreviewed | duplicates merged | inputs with accepted idioms |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| exact | de | 3 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| exact | en | 3 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| dataset_exact | de | 3 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| dataset_exact | en | 3 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| dataset_sourced | de | 3 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| dataset_sourced | en | 3 | 1 | 0 | 3 | 0 | 3 | 0 | 0 | 0 | 0 |

**Per-input public outcomes for `dataset_sourced`**

| input | de | en |
|---|---|---|
| бить баклуши | hit | hit |
| водить за нос | ambiguous | ambiguous |
| пудрить мозги | miss | hit |
| не в своей тарелке | miss | ambiguous |
| ни рыба ни мясо | hit | hit |
| вешать лапшу на уши | hit | hit |
| спустя рукава | miss | hit |
| как рыба в воде | miss | hit |
| бить в одну точку | miss | hit |
| остаться на бобах | miss | hit |
| зарубить на носу | miss | miss |
| гонять луну по небу | miss | miss |

The Kaikki layer raises English coverage from **6/12 to 10/12** and adds English
candidates for H3, H7, H8 and H9. English inputs with accepted idioms rise from
**5/12 to 6/12**. H3 and H7 contribute glosses, H8's candidate is rejected, and H9
contributes an accepted idiom in the sense of persistent effort. The two English
ambiguities (H2 and H4) occur in both dataset arms. German coverage and inputs with
accepted idioms are both **4/12** in both dataset arms, with one ambiguity. H5 contributes
one English candidate with two source locators. The perfective probe contributes three
English glosses and zero accepted idioms.

The separate synthetic check surfaces and rejects all three calques, then excludes each
through the selector used for the accepted-input counts. The same check keeps H1's two
confirmed German idioms. Public coverage and review totals use public rows only.

Publication readiness requires a complete bilingual card, review of the completed card,
and successful schema and invariant validation (§2.6). Retrieval constructs zero
complete cards, so it verifies zero publication-ready cards. Section 3 reports schema
validity and linguistic review of model drafts separately.

### 2.6 Field-by-field CardContent matrix

For every field in `CardContent` (`contract/card-content.schema.json`, validated by
`CardContentValidator.validateContent`): what is deterministically copy/validate/project,
what needs drafting or editorial judgment, and what to do when evidence is missing. Two
contract bounds drive the missing-evidence column: each target requires **1–3 variants**
(`minItems: 1`) and `closenessNote` is **required** on every variant, so a target with zero
projected or drafted variants is **held for drafting/review — never published incomplete**;
warnings are 0–3 and `usageNotes` 0–4. Dictionary prose (glosses, etymologies) is used as
**evidence for original editorial wording**, never copied verbatim into a card.

| CardContent field | Deterministic | Needs drafting / editorial | If evidence missing |
|---|---|---|---|
| `source.phrase` | Copy the submitted/RU display text; validate length ≤160 code points, single-line, non-empty after normalize | — | always present (it is the key) |
| `source.language` | Project `ru` (contract const) | — | n/a |
| `meaning` | Validate only: length, single-line, non-empty | Draft in original wording, using a dataset gloss as *evidence*, never as copy | Draft from the Russian senses; never fabricate — fall back to a conservative gloss |
| `targets[].language` | Project fixed order `de, en` (schema `prefixItems`) | — | n/a |
| `targets[].variants[].phrase` | Project a **confirmed idiom-equivalent** counterpart from an accepted RU→lang row (1–3 per target) | Rank variants; draft an idiomatic variant where the row is descriptive-only or absent | Draft a candidate, mark unreviewed, never publish as equivalent; if the target would have zero variants, hold the whole language for drafting (schema forbids an empty variant list) |
| `targets[].variants[].register` | Validate ≤60 chars, single-line | Choose the human-readable label (dataset gives none) | Default to a neutral label, flag for review |
| `targets[].variants[].closenessNote` | — | Write the semantic-fit / trade-off note (pure editorial); **required on every variant** | Always drafted — an absent note makes the card schema-invalid, so it is never left empty |
| `targets[].variants[].example` | Validate single-line, non-empty, ≤400 | Author a natural target-language sentence | Draft; review for naturalness |
| `targets[].warnings[].phrase` | Project an **accepted** counterpart of kind `warning` (0–3 per target). A `rejected` candidate is never projected by itself; a reviewer must create a separate warning record. | Decide which tempting literal deserves a warning | Empty array is valid — but H3/H6 show tempting calques that **no** source links, so warnings must be authored, not only mined |
| `targets[].warnings[].note` | — | Explain the wrong meaning and the different situation; required field | Draft; never omit |
| `usageNotes[]` | Copy an opposite/contrast line only if a reviewed source states it (in original wording) | Editorial; array length 0–4 so absence is explicit | Empty array is valid |
| `origin.status` | Project `imagery` only when the imagery is transparent from the expression; otherwise `unknown` (enum) | Judge whether an origin is assertable | Prefer `unknown` over inventing |
| `origin.note` | Validate only | Draft caution in original wording, using a *cited* etymology as evidence | State uncertainty explicitly |

The validator's extra invariants (single-line, control-character-free, normalized
non-empty, no duplicate normalized variant within a target, no warning duplicating a ranked
variant) are **copy-time checks**, not generation: every projected or drafted field must
re-satisfy them before persistence, exactly as §4's evidence/review model requires.

## 3. Model comparison: Flash Next with reasoning vs Qwen4 reasoning

### 3.1 Shared setup

- **Prompt version:** `cardcontent-ru-de-en-v1`, identical for both arms. This is a
  research-only prompt written for this spike. It is not the privately configured D1 draft
  prompt, which stays outside the repository. The system
  prompt is the following block (the quoted text is the prompt; sha256 over its UTF-8
  bytes including the final newline: `3ec6113b1679e8451c62e3dfd39b5b831a2d0951efcad09bc4e6fc170b246c67`):

  ```text
  You draft one bilingual phrase card for a Russian idiom. Input: exactly one JSON object, keys "phrase" (Russian), "sourceLanguage" ("ru"), "targetLanguages" (["de","en"]). Output: exactly one JSON object and no other text. Keys: "source" ({"phrase","language":"ru"}), "meaning", "targets", "usageNotes", "origin". "targets" is an array of exactly two objects in the order de, en; each has "language", "variants" (1-3 objects with "phrase", "register", "closenessNote", "example") and "warnings" (0-3 objects with "phrase", "note"). Variants must be real target-language idioms, ranked best first; a word-for-word calque is not a variant. If a tempting literal translation would carry a different meaning, list it under "warnings" with an explanation. "usageNotes" has 0-4 strings. "origin.status" is "imagery" only when the imagery is transparent from the expression itself, otherwise "unknown"; never invent an etymology. Every string is single-line and non-empty.
  ```

- **User turn** — one `LookupRequest`-shaped payload, valid JSON; for example
  `{"phrase": "точить лясы", "sourceLanguage": "ru", "targetLanguages": ["de", "en"]}`
  (a public idiom outside the cohort; **no expected answer appears in the prompt**).
- **Holdouts:** the same 12 public/original phrases as §2.2. One attempt per phrase per model.
- **Per-arm settings, exactly as sent:** non-streaming request to the configured local
  runtime with reasoning/thinking **enabled** (each runtime's default thinking mode —
  neither endpoint exposes a finer reasoning-effort control), `temperature 0.2`,
  completion token cap **4,000** (reasoning + answer share it), 600 s per-attempt deadline.
  - **Flash Next with reasoning** — Mac Studio LAN runtime (model `flash-next`).
  - **Qwen4 with reasoning** — M4 local runtime (model `qwen4`).
- **Planned vs actual attempts:** planned 12 per arm; actual 12 per arm (one attempt each;
  no timeouts forced a re-request).

Why 4,000 and not the approved 16,000: paired arms must share one cap. 4,000 is the cap the
December 11 local-model aggregate used with thinking on (`coordination/eval/run_eval.py`
passes `max_tokens 4000` for the thinking arms), so it is the comparable historical
setting. **#41's approved draft path runs at the 16,000-token cap (#91)**. The truncation
counts in the paired run apply to the measured 4,000-token configurations.

### 3.2 Schema validity is separate from linguistic review

Structural validity was checked against the card-content schema plus the §2.6/§3 invariants
(target order `de,en`; required variant fields; 1–3 variants, ≤3 warnings; normalized
non-empty phrases; no duplicate variant / warning-over-variant).

| metric | Flash Next + reasoning, 4,000 tokens | Qwen4 + reasoning, 4,000 tokens |
|---|---:|---:|
| attempts | 12 | 12 |
| timeouts (≥ deadline) | 0 | 0 |
| **truncated** (`finish_reason=length`) | **9** | 2 |
| returned **no content** (reasoning filled the cap) | 8 | 2 |
| **schema-valid drafts** | **3 / 12** | **7 / 12** |
| completed but schema-invalid | 0 | 3 |
| drafts reviewed | 3 / 12 | 7 / 12 |
| median elapsed per attempt (s) | 168.1 | 38.3 |
| median elapsed per *valid* draft (s) | 104.4 | 36.7 |

The arms are paired (same cap, prompt, holdouts, one attempt). The controlling result: **at
this cap Flash Next's reasoning consumed the whole budget and truncated on 9/12 attempts — 8
of them emitted no answer at all** — while Qwen4 reasoning finished 10/12 and produced 7
schema-valid drafts. Qwen's invalids were **schema defects, not language errors** (a missing
required `warnings` array on two drafts; a malformed targets block on one). The medians
attribute to their tested configurations, not to the models abstractly: Flash ran on the Mac
Studio LAN runtime, Qwen on an M4 local runtime — different hardware, so the latency figures
are per-configuration observations, not a model-vs-model speed law.

The separate Flash 16,000-token configuration has one schema-valid completion in
one probe (178 s, `finish_reason=stop`). Keep that result as a configuration-level
observation. Comparing it with Qwen at 4,000 tokens compares runtime configurations
with different completion budgets. Use **16,000 completion tokens for each arm** in a
future paired quality run, with the same prompt, cohort, deadline and blind rubric.

### 3.3 Blind linguistic review

Outputs were graded with model labels hidden. Rubric: **2** = acceptable as written,
**1** = usable after correction, **0** = wrong or missing. Criteria: source meaning,
counterpart fit & ranking, register, example naturalness, false-friend handling, origin
caution. Only schema-valid drafts are scored (3 Flash, 7 Qwen); truncated attempts stay in
the attempt denominator and are not silently dropped. Review is aggregate-only: per-case
scores and model-attributed output fragments stay private.

Aggregate criterion scores (denominator = drafts × 6 criteria):

| criterion (score distribution over valid drafts) | Flash (3 drafts / 18) | Qwen (7 drafts / 42) |
|---|---|---|
| 2 (acceptable as written) | 17 | 40 |
| 1 (usable after correction) | 1 | 2 |
| 0 (wrong or missing) | 0 | 0 |
| invented expressions among ranked variants | 0/3 | 0/7 |
| unsupported origin claims | 0/3 | 0/7 |
| schema-valid drafts rejected for wrong top counterpart | 0/3 | 0/7 |

Aggregate error categories (a draft can appear in more than one row):

| error category | Flash (3 valid drafts) | Qwen (7 valid drafts) |
|---|---|---|
| top German variant mis-ranked (wrong idiom placed above a correct one) | 1/3 | 0/7 |
| top English variant descriptive rather than idiomatic | 0/3 | 1/7 |
| mangled target-language example sentence | 0/3 | 1/7 |
| every tempting literal in the draft named as a warning, not a variant | 3/3 | 7/7 |
| origin handled as `unknown` unless the imagery is transparent | 3/3 | 7/7 |

**Paired quality comparison: inconclusive.** Matching the original validity flags
privately gives **3 jointly schema-valid cases out of 12** at the common 4,000-token
cap. The distributions above describe each arm's independently valid drafts. The
future 16,000-token run should report the count of jointly valid cases and paired
scores over that denominator.

- **Dataset candidate review** (§2.5): the sourced layer returns 7 idiomatic and
  1 descriptive German candidate, and 16 idiomatic, 17 descriptive, 4 rejected and
  1 unreviewed English candidate. These counts describe retrieval, separately from
  draft review.
- **Reviewer edit burden (aggregate):** 1 of 3 Flash valid drafts needed a re-rank; 2 of 7
  Qwen valid drafts needed at least one edit (one idiomatic variant drafted; one example
  rewritten).
- **Missing review dimension (labeled):** review is one bilingual reviewer strong in Russian
  and English and at second-language level in German. A German-native fluent pass on DE
  register labels and DE example idiomaticity is the unaddressed dimension; DE-side scores
  carry that caveat.

**Historical evidence (not re-run here):** the 2026-12-13 Flash-reasoning trial (46 cards from
49 phrases, 42 s median time-to-final-draft) and the December 11 local-model aggregate
(Flash-nothink / Qwen-nothink / Qwen-think scored against a separate reference, thinking arms
at the 4,000-token cap) are treated as prior evidence, not as this spike's paired result;
#41's unseen-phrase draft run at the 16,000 cap is the right place for a full quality
comparison and is out of scope here.

## 4. Ontology sketch and worked graph

The smallest useful ontology separates **expressions** (surface phrases) from **senses**
(meanings), lets senses optionally share a **concept**, and attaches provenance and review
status to **directed** counterpart assertions.

```
Expression(id, language, displayText, normalizedText)
Sense(id, expressionId, gloss, conceptId?)
Concept(id, label)
Counterpart(fromSenseId, toSenseId, kind, reviewStatus, evidenceIds, rank?)   # directed, per-sense
Evidence(id, source, locator)
```

`kind ∈ {variant, warning}`; `reviewStatus ∈ {unreviewed, accepted, rejected}`; **`rank` is
an explicit reviewer-assigned integer (1 = best) carried by accepted variant edges** — it is
data, not the arrival order of query results. Counterpart edges are **directed from one
language's sense to another's**; there is no undirected "equivalence," and no edge may be
inferred by reversing or chaining other edges — only an explicit, sourced edge exists.
`rejected` removes a record from every projection; only `accepted` records of kind `warning`
fill the warning slot.

### 4.1 Worked Russian → German → English example

The §2.4 function `worked_comparison()` defines one set of directed counterpart records
for a subset of H1's public candidates. It supplies both the flat list and the graph's
outbound adjacency lists. The fields below are identical in both representations. The
dataset locators attest the Russian-to-target candidates. The target-sense IDs, edge
status, ranks, warning and German-to-English review proposal are editorial. Edge-level
acceptance here includes the decision to rank and project an edge. Section 2's
linguistic review only checks whether a target can serve as an idiom for the source sense.

| source sense | target sense | direction | display text | evidence | edge status | rank | kind |
|---|---|---|---|---|---|---:|---|
| бить баклуши#s1 | de:blaumachen#s1 | ru→de | blaumachen | ruwiktionary:14177146#Перевод/block1 | accepted | 1 | variant |
| бить баклуши#s1 | de:eine ruhige Kugel schieben#s1 | ru→de | eine ruhige Kugel schieben | ruwiktionary:14177146#Перевод/block1 | accepted | 2 | variant |
| бить баклуши#s1 | en:fool around#s1 | ru→en | fool around | ruwiktionary:14177146#Перевод/block1 | unreviewed | — | variant |
| бить баклуши#s1 | en:twiddle one's thumbs#s1 | ru→en | twiddle one's thumbs | kaikki:2026-10-30#line15948/sense1 | unreviewed | — | variant |
| бить баклуши#s1 | de:Bakluschen schlagen#literal | ru→de | Bakluschen schlagen | editorial:worked-example | accepted | — | warning |
| de:blaumachen#s1 | en:twiddle one's thumbs#s1 | de→en | twiddle one's thumbs | editorial:worked-example | unreviewed | — | variant |

### 4.2 Multiple senses and missing links

H2 resolves both the deception sense and the regional family-command sense, with links
only for the deception sense. H4 resolves the readings declared in §2.2, keeping the
source of each assertion. For a sense with zero links in a target language, the outbound
lookup returns no candidate there. A draft can propose a new unreviewed directed record
with evidence. Review supplies the status and rank needed for projection.

### 4.3 Comparing outbound lookups

For `бить баклуши#s1`, both functions return the same five full records. The accepted
German variants sort by ranks 1 and 2, the German warning stays in the warning slot, and
the two direct Russian-to-English candidates await edge-level review. The equality
check also runs from `de:blaumachen#s1`, which returns one editorial, unreviewed
German-to-English record. That edge is independent of the Kaikki Russian-to-English
assertion for the same English target sense. Direct lookups use the asserted source ID
and never chain or reverse records.

The example demonstrates that a flat table and a graph can carry identical directed,
sense-level editorial and evidence fields. The graph provides an outbound adjacency
view of those records. The experiment shows equal retrieval and ranks from equal facts.

## 5. Recommendation

1. **Deterministic vs editorial split.** Keep deterministic everything the contract already
   pins and everything the dataset already supplies as a *locator or accepted edge*:
   normalization/keys, structural + invariant validation, `source`/`targets[].language`, and
   any **accepted** counterpart row of kind `variant` (project as a ranked variant with evidence). Everything
   requiring judgment is editorial: the English `meaning`, variant **ranking**, `register`,
   `closenessNote`, `example`, the false-friend **warnings** for literals the dataset does
   **not** link (H3/H6-style traps), and `origin`. Missing evidence → draft a candidate
   marked `unreviewed`, never publish it as an equivalent; a target that would end up with
   zero variants is **held for drafting**, never published incomplete; prefer `unknown`
   origin over an invented derivation; use dictionary prose as evidence for original
   wording, never as copy.

2. **Role of drafting and human review.** Sourced retrieval covers 4/12 German inputs and
   10/12 English inputs, with accepted idioms for 4/12 and 6/12 respectively. Use drafts
   to propose candidates where equivalents are missing or descriptive, and have a
   reviewer confirm meaning, rank and card wording. Measure publication readiness only
   once complete reviewed cards pass schema and invariant checks.

3. **Model decision and next quality run.** At the common 4,000-token cap, Qwen4 reasoning
   produced 7/12 schema-valid drafts and Flash Next reasoning 3/12. Flash truncated on
   9/12 attempts with eight empty answers. Retain the approved D1 Flash setting and
   test both arms at **16,000 tokens**, using the same cohort and blind rubric plus a
   German-native review pass. Report the aggregate number of jointly valid cases and
   the paired quality results over those cases. A comparison that reuses Qwen's
   4,000-token attempts is a runtime-configuration comparison.

4. **Smallest justified follow-up.** Store reviewed directed, sense-level counterpart
   records with evidence, rank and warning kind. A flat relational table can hold the
   facts in §4. The adjacency representation is useful when querying outbound relations.
   Compare completed, reviewed and validated cards in a follow-up using §2.5 as the
   retrieval baseline. The PoC card holds one sense per `(source_language, normalized_phrase)`.
   A projection must therefore start from exactly one reviewer-selected `sourceSenseId`.
   For an ambiguous input (H2, H4), hold the card until a reviewer selects the sense, and
   never merge edges from different senses. Serving several senses per phrase needs a
   separate contract and key decision.

## 6. Privacy / publication check

The note contains public dataset facts and locators, clearly labeled author-original
examples, methods and aggregate findings. Keep private evaluation records, case-linked
model outcomes, raw responses, model-attributed fragments, endpoints and credentials
outside the repository. Review the final diff and every patch in the publication range
against that boundary before publishing.
