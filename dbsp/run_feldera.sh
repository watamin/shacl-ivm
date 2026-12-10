#!/usr/bin/env bash
# run_feldera.sh WORKLOAD B WORKERS MAX_BATCHES WARMUP OUT.jsonl [REPS=1]
# Feldera/DBSP generic-IVM baseline: SHACL -> Feldera SQL -> DBSP circuit driven directly from Rust.
# One JSON line per run (system=feldera-dbsp, label "<workload>|b=<b>|rep=<r>").
# With CHECK=1 (default) a separate correctness run (not timed for the results file) compares the maintained report
# with our engine's recomputation at batches 0, n/2 and n; its line goes to OUT-check.jsonl.
set -eu
w=$1; b=$2; workers=$3; maxb=$4; warm=$5; out=$(realpath -m "$6"); reps=${7:-1}
F=/path/to/shacl-ivm/work/feldera
nb=$(( maxb + warm ))
B=$F/${WLROOT:-wl}/$w/b$b${BSUF:-}
if [ ! -f $B/prep.done ] || [ "$(cut -d' ' -f3 $B/prep.done)" -lt $nb ]; then $F/prep.sh $w $b $nb; fi
nbp=$(cut -d' ' -f3 $B/prep.done)
# one circuit per (shapes, initial data): rebuild only when the translated program differs
if [ ! -x $F/${WLROOT:-wl}/$w/shaclbench ] || ! cmp -s $B/program.sql $F/${WLROOT:-wl}/$w/program.sql; then
  $F/build_wl.sh $B
  cp $B/shaclbench $F/${WLROOT:-wl}/$w/shaclbench; cp $B/program.sql $F/${WLROOT:-wl}/$w/program.sql; cp $B/build.json $F/${WLROOT:-wl}/$w/build.json
fi
BIN=$F/${WLROOT:-wl}/$w/shaclbench
# memory cap (cgroup, no swap) and wall-clock cap per run; a failed run is recorded as a JSON line with "failed"
MEMMAX=${MEMMAX:-24G}; TMAX=${TMAX:-2h}
RUN="systemd-run --user --scope -q -p MemoryMax=$MEMMAX -p MemorySwapMax=0 timeout $TMAX taskset -c ${PINCPUS:-8-15,24-31}"
fail() { echo "{\"system\":\"feldera-dbsp\",\"label\":\"$1\",\"workers\":$workers,\"failed\":\"exit $2 (MemoryMax=$MEMMAX, timeout=$TMAX)\"}" >> $3; }
if [ "${CHECK:-1}" = 1 ]; then
  mid=$(( nbp / 2 ))
  $RUN $BIN --dir $B --workers $workers --warmup 0 --max-batches $nbp --check 0,$mid,$nbp \
    --label "$w|b=$b|check|w=$workers" --out ${out%.jsonl}-check.jsonl 2>> $B/run.log > /dev/null \
    || fail "$w|b=$b|check|w=$workers" $? ${out%.jsonl}-check.jsonl
fi
for rep in $(seq 1 $reps); do
  $RUN $BIN --dir $B --workers $workers --warmup $warm --max-batches $maxb \
    --label "$w|b=$b|rep=$rep" --empty-steps 50 --out $out 2>> $B/run.log || fail "$w|b=$b|rep=$rep" $? $out
done
