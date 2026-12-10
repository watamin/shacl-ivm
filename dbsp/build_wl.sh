#!/usr/bin/env bash
# build_wl.sh WL_DIR : SQL -> Rust (Feldera SQL compiler) -> release binary WL_DIR/shaclbench
set -eu
source /path/to/shacl-ivm/env.sh; source /path/to/opt/rust/env.sh
W=$(realpath "$1")
cd /path/to/shacl-ivm
C=baselines/feldera/sql-to-dbsp-compiler/SQL-compiler/target/sql2dbsp-jar-with-dependencies.jar
H=work/feldera/harness
t0=$(date +%s.%N)
taskset -c 8-15,24-31 java -Xmx6g -jar $C --handles --alltables -i -o $W/circuit.rs $W/program.sql 2> $W/sqlc.log || { cat $W/sqlc.log; exit 1; }
t1=$(date +%s.%N)
# the generated file enables jemalloc heap profiling (prof:true); drop that for benchmarking
sed -e '/export_name = "malloc_conf"/,+1d' $W/circuit.rs > $H/src/lib.rs
cp $W/stubs.rs $H/src/stubs.rs 2>/dev/null || echo "" > $H/src/stubs.rs
[ -f $H/src/udf.rs ] || echo "" > $H/src/udf.rs
export CARGO_TARGET_DIR=/path/to/shacl-ivm/work/feldera/target
(cd $H && taskset -c 8-15,24-31 cargo build --release -j 6 2> $W/cargo.log) || { tail -50 $W/cargo.log; exit 1; }
t2=$(date +%s.%N)
cp $CARGO_TARGET_DIR/release/shaclbench $W/shaclbench
echo "{\"wl\":\"$(basename $(dirname $W))/$(basename $W)\",\"sqlc_s\":$(echo "$t1-$t0"|bc),\"rustc_s\":$(echo "$t2-$t1"|bc),\"sql_views\":$(grep -c 'VIEW' $W/program.sql),\"rust_lines\":$(wc -l < $W/circuit.rs)}" | tee $W/build.json
