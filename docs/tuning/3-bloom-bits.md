# 3. Bloom filter at 6, 10 and 14 bits per key

**Hypothesis** (design 15.5): the measured false-positive rate matches the formula in design 4.5,
`p ≈ (1 − e^(−kn/m))^k` with `k = (m/n) ln 2` probes. **Answer:** it does, within 4% of its value.

## The change

Bits per key became an engine setting (`LsmEngine.Options.bloomBitsPerKey`, 10 by default), with
`bits × ln 2` probes rounded: 4, 7 and 10. Each filter already stores its probe count, so files built at
different settings are read side by side and the file format is unchanged.

## The filter alone

`BloomFilterTest.theMeasuredRateMatchesTheFormulaAtEachSetting`: 100,000 keys, 1,000,000 absent probes.

| bits per key | probes | measured | formula |
|---:|---:|---:|---:|
| 6 | 4 | 5.638% | 5.606% |
| 10 | 7 | 0.825% | 0.819% |
| 14 | 10 | 0.115% | 0.120% |

The test fails if any setting drifts more than a quarter from the formula.

## In the engine

`tars-bench engine --engines tars --keys 100000 --memtable 1048576 --clients 32 --bloom-bits N`: a 1 MiB
memtable spreads the data over several SSTables (2 files checked per read). One run per setting.

| bits per key | false positives, measured in the engine | data blocks per missing-key read | missing-key reads/s | filter size |
|---:|---:|---:|---:|---:|
| 6 | 5.58% | 0.11 | 1.56 M | 0.6% of data |
| 10 | 0.815% | 0.02 | 1.79 M | 1.0% |
| 14 | 0.125% | 0.00 | 1.80 M | 1.4% |

Going from 6 to 10 bits saves a block read on one missing-key read in ten and is worth 15% of
missing-key throughput. Going from 10 to 14 costs 40% more filter memory for no measurable gain here,
because the block cache held the few blocks that false positives read; with a cold cache and a real disk
each of those is a disk read, which 9b measures.

**Kept:** 10 bits per key, as designed.

**A benchmark bug found on the way.** The "read missing" phase used keys with a different first letter
(`muser…`), which sort before every stored `user…` key, so each file was ruled out by its key range and no
bloom filter was ever asked: the phase showed 0 files checked. Missing keys now sort between stored ones
(`user…0042#` lies between keys 42 and 43), so only the filter can rule a file out, as design 15.3
intends.

## Flame graphs

[6 bits](flames/3-bloom-6-cpu.html) and [10 bits](flames/3-bloom-10-cpu.html), each a whole engine run. Reads
are a small part of the run's processor time (the fills dominate); `BloomFilter.build` takes 1.8% at 6
bits and 0.8% at 10 of the sampled time, and the read path is under 1% in both, so the difference shows in
the counts above rather than in the graphs.
