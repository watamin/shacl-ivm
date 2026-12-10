#!/usr/bin/env bash
# prep.sh WORKLOAD B NBATCHES : translate shapes, encode data/stream, oracle reports -> wl/WORKLOAD/bB
set -eu
cd /path/to/shacl-ivm
source env.sh
w=$1; b=$2; nb=$3
D=data
declare -A DATA SHAPES
DATA[lubm-skg1]=$D/trav-shacl-tib-0035739/lubm-turtle/lubm-skg-1.ttl;   SHAPES[lubm-skg1]=bench/workloads/lubm/lubm-shapes.ttl
DATA[lubm-mkg1]=$D/trav-shacl-tib-0035739/lubm-turtle/lubm-mkg-1.ttl;   SHAPES[lubm-mkg1]=bench/workloads/lubm/lubm-shapes.ttl
DATA[dbpedia1000]=bench/workloads/dbpedia/dbpedia_ende1000.nt;           SHAPES[dbpedia1000]=bench/workloads/dbpedia/dbpedia_shape30.ttl
DATA[era-es]=$D/era-rinf-kg/derived/ES.nt,$D/era-shacl-benchmark/data/vocabularies/ontology.ttl,$D/era-shacl-benchmark/data/vocabularies/vocabularies.ttl
SHAPES[era-es]=bench/workloads/era/era-ivm-shapes.ttl
DATA[wikidata-s]=bench/workloads/wikidata/wikidata_wds.nt;              SHAPES[wikidata-s]=bench/workloads/wikidata/wikidata_shape100.ttl
if [ -d work/feldera/cov/$w ]; then
  S=work/feldera/cov/$w; DA=$S/data.nt; SH=$S/shapes.ttl; ST=$S/stream.patch
elif [ -d bench/workloads/stress/$w ]; then
  S=bench/workloads/stress/$w; DA=$S/data.nt; SH=$S/shapes.ttl; ST=$S/stream.patch
else
  DA=${DATA[$w]}; SH=${SHAPES[$w]}; ST=bench/workloads/streams/$w-b$b${BSUF:-}.patch
fi
O=work/feldera/${WLROOT:-wl}/$w/b$b${BSUF:-}
mkdir -p $O
mid=$(( nb / 2 ))
taskset -c 8-15,24-31 java -Xms2g -Xmx6g ${PREPOPTS:-} -cp ${PREPJAR:-work/feldera/impl/harness/target/shivm-harness.jar} shivm.feldera.FelderaPrep \
  --shapes $SH --data $DA --stream $ST --out $O --max-batches $nb --check 0,$mid,$nb 2> >(grep -v SLF4J > $O/prep.log)
echo "$w $b $nb" > $O/prep.done
