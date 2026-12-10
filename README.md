# Exact incremental maintenance of SHACL validation reports

This repository holds the source code that accompanies the paper *Exact Incremental Maintenance of SHACL Validation Reports over Evolving Knowledge Graphs*. It contains the maintainer, the plan verifier, the benchmark harness, the DBSP (Feldera) baseline translation and the scripts that build the update streams and the paper's tables. It holds no data, results or third-party code; the data sources are listed in the paper's supplementary material.

The Java code in `java/` compiles to class files whose bytecode is identical to the build used for the paper's final measurements.

## Layout

| Directory | Contents |
|---|---|
| `java/core` | Graph indexes, shapes model, path automata (`PathNfa`), evaluator (`Evaluator`, `FullValidator`), maintainer with router (`ivm/Maintainer`), compiled plan and certificate (`cert/Certificate`) |
| `java/verifier` | Independent plan verifier (`Verifier`, strict JSON decoder); shares only the RDF parser with `core` |
| `java/harness` | Benchmark and test drivers: `Bench` (stream replay), `DiffTest`/`RandomWorld` (differential tests), `W3cSuite`, `JenaCross`, `ExternalCross`, `CertCheck`/`CertCorpus`, `PlanMutation`, `MaintFaults`, `Census`/`CensusV15` (applicability study), `StreamGen`, `StressGen`, `UpshaclCompare`, `ShaclSailTruth`, ... Each class documents its usage in its header comment |
| `java/core/src/test` | PIT oracles used for the compiler mutation experiments |
| `java/baseline-rdf4j` | RDF4J ShaclSail driver (built separately, see below) |
| `java/baseline-topbraid` | TopBraid SHACL driver |
| `dbsp/translator` | SHACL-to-Feldera-SQL translation (`ShaclSql`) and input preparation (`FelderaPrep`); these two classes compile in the `shivm.feldera` package of the harness |
| `dbsp/harness` | Rust driver that runs the compiled DBSP circuit on a stream (`Cargo.toml` expects a Feldera checkout, tag v0.393.0) |
| `dbsp/*.sh`, `dbsp/compare.py` | Translation, build and run scripts for the DBSP comparison |
| `tools/wikidata` | Conversion of the Wikidata incremental dump to truthy RDF events (`live/wd2events.py`), type fetching, EntitySchema translation (`entityschemas/translate.py`) and hierarchy extraction |
| `tools/cgmes` | CGMES conversion, difference-model and stream construction |
| `tools/baselines` | BEAR-B stream construction, pySHACL drivers, UpSHACL driver and a description of the changes that run UpSHACL against a local Virtuoso (`UPSHACL-CHANGES.md`) |
| `analysis` | Scripts that generate the paper's tables, figures and number macros from the result files (they expect `results/*.jsonl` next to `analysis/` and write to `paper/tables/`; run `gen_tables6.py` before `gen_p6.py`) |

## Building

Requirements: JDK 21 and Maven 3.9.

```
cd java
mvn -DskipTests package                 # core, verifier, harness, baseline-topbraid
mvn -f baseline-rdf4j/pom.xml package    # RDF4J ShaclSail driver (needs JDK 25)
```

The harness jar with all dependencies is `java/harness/target/shivm-harness.jar`.

## Running a stream

```
java -Xms8g -Xmx40g -XX:+UseParallelGC -cp java/harness/target/shivm-harness.jar shivm.harness.Bench \
     --system shivm --shapes shapes.ttl --data data.nt --stream stream.patch \
     --warmup 5 --check --label demo --out result.jsonl
```

System names used in the paper:

| Paper | `--system` |
|---|---|
| Ours (default, cost-based router) | `shivm` |
| no router | `shivm-norouter` |
| shape-level | `shivm-shape` |
| Recompute (ours) | `full-ours` |
| filter | `filter-full` |
| Jena | `jena-full` |

Router constants can be changed with `-Drouter.ewma`, `-Drouter.factor`, `-Drouter.period`, `-Drouter.preExplore`, `-Drouter.seedRule` and `-Drouter.coverRule` (see `Bench` and `Maintainer`).

A stream file (`.patch`) has a `PRELUDE` block applied before measurement, then batches delimited by `TX` and `TC`, each a list of `D` (delete) and `A` (insert) lines with N-Triples (`Patch.java`). `StreamGen` and `StressGen` produce the random and stress streams.

## Notes

Paths in scripts are written relative to a placeholder root `/path/to/shacl-ivm`; adjust them to your checkout. Scripts that query Wikidata use the generic User-Agent `shacl-ivm-research-bot/0.1` and rate-limited batches.

## License

The code in this repository is released under the Apache License 2.0 (see `LICENSE`). Third-party systems used as baselines (Apache Jena, RDF4J, TopBraid SHACL, pySHACL, UpSHACL, Feldera) keep their own licenses and are not included.

## Citation

If you use this code, please cite the paper; see `CITATION.cff`.
