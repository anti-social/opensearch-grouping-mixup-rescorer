# GroupingMixupRescorer performance

The rescorer works on primitive arrays: packed `long` sort keys instead of comparators over objects, a dense `int`
group id per hit, positions in one pass, and cached boxed `_pos` values. It returns the same hits in the same order
with bit-identical scores as v0.2.7: `GroupingMixupRescorerTests` passes unchanged.

## Benchmark

`src/jmh` measures one `rescore()` call on a window of hits, the way `grouping_mixup` runs on every shard:

- in-memory index of 500 000 documents in 10 segments, 5 % of them without a group value;
- group field `integer` or `keyword`, 1 000 or 100 000 distinct groups;
- window of 5 000 or 10 000 hits;
- the cheapest decline script, `1 / (_pos + 1)`; `scriptCost` adds a fixed amount of work per execution
  to model heavier scripts;
- `BASELINE` returns the hits unchanged; the rescorer's cost is `CURRENT - BASELINE`.

Run:

```
./gradlew jmh -Pjmh.args="-prof gc"
./gradlew jmh -Pjmh.include=GroupingMixupRescorerBenchmark -Pjmh.results=build/jmh.json
```

The benchmarks are not part of `check`, `assemble` or the plugin bundle.

## v0.2.7

Corretto 21.0.12, JMH 1.37, `-f 1 -wi 5 -i 5 -w 1s -r 1s -prof gc`. Rescorer cost per call (one shard), µs, and
bytes allocated per hit.

| field | groups | window | µs | B/hit |
|---|---|---|---|---|
| int | 1k | 5 000 | 2 833 ± 154 | 662 |
| int | 1k | 10 000 | 6 448 ± 220 | 679 |
| int | 100k | 5 000 | 3 029 ± 436 | 692 |
| int | 100k | 10 000 | 6 696 ± 331 | 715 |
| keyword | 1k | 5 000 | 4 103 ± 172 | 1 003 |
| keyword | 1k | 10 000 | 9 120 ± 490 | 1 014 |
| keyword | 100k | 5 000 | 4 257 ± 145 | 682 |
| keyword | 100k | 10 000 | 10 760 ± 501 | 1 257 |

Where the time goes (JFR, window 5 000, 1k groups):

| frame | integer | keyword |
|---|---|---|
| group-sort comparator lambda + `Integer.compare` + `TimSort` | ~50 % | ~45 % |
| `HashMap.getNode` / `resize` / `putVal` (lookups by boxed doc id) | ~14 % | ~9 % |
| `ArraysSupport.mismatch` (comparing group `BytesRef`s) | ~9 % | — |
| terms dictionary (`LZ4.decompress`, `readByte`) | — | ~4 % |

The rescore is dominated by object sorts whose comparator looks up `HashMap<Integer, HitScriptData>` twice per
comparison, not by reading doc values.

## What changed

1. **Primitive sorts instead of object sorts with hash lookups.** The window is sorted once by doc id as packed
   `doc << 32 | index` longs. Every later step works on arrays indexed by the hit's rank in doc order `r`
   (it grows with the doc id, so it breaks ties exactly like the doc id). The score-ordered passes sort
   `~floatToSortableInt(score) << 32 | r` longs (`-0.0` normalized to `0.0`, as the old comparator treated them).
   No `HashMap<Integer, ...>`, no per-hit object, no `BytesRef` copy per hit.
2. **Positions without sorting by group.** Groups only need equality, not order: every hit gets a dense group id,
   then hits are visited by (score desc, doc asc) and `position = groupSize[groupId]++`.
3. **Group ids without the bytes view where it is exact.**
   - numeric `byte/short/integer/long/date/half_float/float/double`: the long value (or `doubleToLongBits`, which
     makes all NaNs one key like `Double.toString` does) in a `LongIntHashMap`. A multi-valued document keeps the
     old rule: the smallest decimal string (`[9, 10]` groups as `10`), because the bytes view sorts values as bytes.
   - keyword (ordinals): per segment, hits are sorted by segment ordinal and every distinct term is read once with
     `lookupOrd` in increasing order (each terms-dictionary block is decoded once) and hashed into a `BytesRefHash`.
     Documents without a value share the group of the empty term, as before.
   - anything else (`date_nanos`, `unsigned_long`, `boolean`, ...): the bytes view, hashed into a `BytesRefHash`.
4. **Boxed `_pos` is cached** (`Double` for positions < 1024): no boxing allocation per hit.
5. NaN scores fall back to the old comparator: packed keys cannot order NaN the way it did.

The script is still executed once per hit, in doc id order, with one instance per segment, and `_pos` is still put
into `getParams()`; scripts see exactly the same values.

## Results

Same benchmark and environment, all rows from one run:

| field | groups | window | v0.2.7 µs | now µs | speedup | v0.2.7 B/hit | now B/hit |
|---|---|---|---|---|---|---|---|
| int | 1k | 5 000 | 2 833 | 386 | 7.3x | 662 | 50 |
| int | 1k | 10 000 | 6 448 | 952 | 6.8x | 679 | 35 |
| int | 100k | 5 000 | 3 029 | 409 | 7.4x | 692 | 79 |
| int | 100k | 10 000 | 6 696 | 1 098 | 6.1x | 715 | 71 |
| keyword | 1k | 5 000 | 4 103 | 603 | 6.8x | 1 003 | 80 |
| keyword | 1k | 10 000 | 9 120 | 1 307 | 7.0x | 1 014 | 51 |
| keyword | 100k | 5 000 | 4 257 | 2 034 | 2.1x | 682 | 516 |
| keyword | 100k | 10 000 | 10 760 | 3 412 | 3.2x | 1 257 | 118 |

With `scriptCost=100` (~150 ns of extra work per script execution, closer to Painless), window 5 000, 1k groups:
int 3 472 → 1 040 µs (3.3x), keyword 4 683 → 1 295 µs (3.6x); the script executions are then the largest part.

Keyword fields with 100k groups gain least: nearly every hit is its own term, so `lookupOrd` and hashing still run
about once per hit.

## Known issues, also in v0.2.7

- When the window is smaller than the collected hits, the hits below the window get `score -= delta`. In float the
  first of them can end one ulp above the last rescored hit, which trips the `topdocs should be sorted after
  rescore` assertion on nodes with `-ea`. Fix (not applied): `hit.score = Math.min(hit.score - deltaScore,
  minRescoredScore)`.
- NaN scores have no defined order. Both versions sort them with a comparator that treats NaN as equal to every
  score, which `Arrays.sort` may reject above 32 hits.
