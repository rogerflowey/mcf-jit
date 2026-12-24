#!/usr/bin/env bash
set -euo pipefail

# Phase 3 Reproducible Real-Mixin Headless Evaluation & Regression Runner.
#
# Usage:
#   scripts/run-eval.sh <mc-version> [options]
#
# Options:
#   --quick                     Faster run (warmup=24, measure=30 instead of warmup=40, measure=60)
#   --verify                    Enable strict -Dmcfjit.verify=true -Dmcfjit.verify.failFast=true
#   --workloads a,b,c           Subset of workload IDs to run
#   --modes vanilla,turbo,jit   Subset of modes (default: vanilla,turbo,jit)
#   --adv-iters N               Advancement benchmark iterations (default: 1000, 0 to skip)
#   --save-baseline             Save passing JSON + Markdown into evaluation/baselines/<mc-ver>.*
#   --compare-baseline <path>   Compare against baseline JSON and gate on regressions
#   --out-dir <dir>             Directory for eval-result.json and eval-report.md

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <mc-version> [--quick] [--verify] [--save-baseline] [--compare-baseline <json>]" >&2
  exit 2
fi

MC_VER="$1"
shift

QUICK=0
VERIFY=0
WORKLOADS=""
MODES="vanilla,turbo,jit"
ADV_ITERS=1000
SAVE_BASELINE=0
COMPARE_BASELINE=""
OUT_DIR=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --quick) QUICK=1; shift ;;
    --verify) VERIFY=1; shift ;;
    --workloads) WORKLOADS="$2"; shift 2 ;;
    --modes) MODES="$2"; shift 2 ;;
    --adv-iters) ADV_ITERS="$2"; shift 2 ;;
    --save-baseline) SAVE_BASELINE=1; shift ;;
    --compare-baseline) COMPARE_BASELINE="$2"; shift 2 ;;
    --out-dir) OUT_DIR="$2"; shift 2 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DP_SRC="$ROOT_DIR/evaluation/datapack"

case "$MC_VER" in
  1.20.4)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":26,"description":"MCF-JIT Phase 3 Evaluation Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  1.21.1)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":48,"description":"MCF-JIT Phase 3 Evaluation Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  1.21.4)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":61,"description":"MCF-JIT Phase 3 Evaluation Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  1.21.8)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":81,"description":"MCF-JIT Phase 3 Evaluation Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  1.21.11)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":94,"min_format":94,"max_format":94,"description":"MCF-JIT Phase 3 Evaluation Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  26.1.2|26.3|26.4.1)
    GRADLE_ROOT="$ROOT_DIR/mc26"
    RUN_DIR="$ROOT_DIR/mc26/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":101,"min_format":94,"max_format":999,"description":"MCF-JIT Phase 3 Evaluation Suite"}}'
    REQUIRED_JAVA_MAJOR=25
    ;;
  *)
    echo "Unsupported MC version: $MC_VER" >&2
    exit 2
    ;;
esac

if [[ -z "${JAVA_HOME:-}" ]]; then
  for cand in "${GRADLE_USER_HOME:-$HOME/.gradle}"/jdks/*; do
    if [[ -x "$cand/bin/java" ]]; then
      ver=$("$cand/bin/java" -version 2>&1 | head -n1 | sed -nE 's/.*"([0-9]+).*/\1/p')
      if [[ "$ver" == "$REQUIRED_JAVA_MAJOR" ]]; then
        export JAVA_HOME="$cand"
        break
      fi
    fi
  done
fi

if [[ "$QUICK" -eq 1 ]]; then
  WARMUP=24
  C2_WARMUP=8
  MEASURE=30
else
  WARMUP=40
  C2_WARMUP=12
  MEASURE=60
fi

if [[ -z "$OUT_DIR" ]]; then
  OUT_DIR="$RUN_DIR/eval-out"
fi
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
OUT_JSON="$OUT_DIR/eval-result.json"
OUT_MD="$OUT_DIR/eval-report.md"

echo "=== Preparing reproducible real-Mixin evaluation server for MC $MC_VER (warmup=$WARMUP, measure=$MEASURE) ==="
rm -rf "$RUN_DIR/world" "$RUN_DIR/logs" "$OUT_JSON"
mkdir -p "$RUN_DIR/world/datapacks/mcfjit_eval"
cp -R "$DP_SRC/." "$RUN_DIR/world/datapacks/mcfjit_eval/"

if [[ "$MC_VER" == 1.20.* ]]; then
  # MC 1.20.4 (pack_format 26) uses plural datapack folders and requires JSON array for BlockPredicate "blocks".
  mv "$RUN_DIR/world/datapacks/mcfjit_eval/data/eval/function" \
     "$RUN_DIR/world/datapacks/mcfjit_eval/data/eval/functions"
  mv "$RUN_DIR/world/datapacks/mcfjit_eval/data/eval/predicate" \
     "$RUN_DIR/world/datapacks/mcfjit_eval/data/eval/predicates"
  python3 - "$RUN_DIR/world/datapacks/mcfjit_eval/data/eval/predicates" <<'PY'
import glob, json, os, sys

def convert(node):
    if isinstance(node, list):
        return [convert(x) for x in node]
    if isinstance(node, dict):
        out = {}
        for k, v in node.items():
            if k == "blocks" and isinstance(v, str):
                out[k] = [v]
            else:
                out[k] = convert(v)
        return out
    return node

for p in glob.glob(os.path.join(sys.argv[1], "*.json")):
    data = json.load(open(p, "r", encoding="utf-8"))
    json.dump(convert(data), open(p, "w", encoding="utf-8"), indent=2)
PY
fi

if [[ "$MC_VER" == 26.3* || "$MC_VER" == 26.4* ]]; then
  # MC 26.3+ renamed LootItemCondition discriminator key from "condition" to "type"
  python3 - "$RUN_DIR/world/datapacks/mcfjit_eval/data/eval/predicate" <<'PY'
import glob, json, os, sys

def convert(node):
    if isinstance(node, list):
        return [convert(x) for x in node]
    if isinstance(node, dict):
        return {("type" if k == "condition" else k): convert(v) for k, v in node.items()}
    return node

for p in glob.glob(os.path.join(sys.argv[1], "*.json")):
    data = json.load(open(p, "r", encoding="utf-8"))
    json.dump(convert(data), open(p, "w", encoding="utf-8"), indent=2)
PY
fi

printf '%s\n' "$PACK_META" > "$RUN_DIR/world/datapacks/mcfjit_eval/pack.mcmeta"
printf 'eula=true\n' > "$RUN_DIR/eula.txt"
cat > "$RUN_DIR/server.properties" <<'EOF'
online-mode=false
difficulty=peaceful
level-name=world
level-type=minecraft\:flat
generate-structures=false
spawn-protection=0
spawn-monsters=false
spawn-animals=false
spawn-npcs=false
max-tick-time=-1
pause-when-empty-seconds=0
server-port=0
enable-status=false
EOF

JVM_ARGS="-Xms2G -Xmx2G -XX:+UseG1GC -Dmcfjit.bench.run=true -Dmcfjit.bench.out=$OUT_JSON -Dmcfjit.bench.warmup=$WARMUP -Dmcfjit.bench.c2Warmup=$C2_WARMUP -Dmcfjit.bench.measure=$MEASURE -Dmcfjit.bench.modes=$MODES -Dmcfjit.bench.advIters=$ADV_ITERS -Ddatapack_turbo.enableBenchAdv=true"
if [[ -n "$WORKLOADS" ]]; then
  JVM_ARGS="$JVM_ARGS -Dmcfjit.bench.workloads=$WORKLOADS"
fi
if [[ "$VERIFY" -eq 1 ]]; then
  JVM_ARGS="$JVM_ARGS -Dmcfjit.verify=true -Dmcfjit.verify.failFast=true"
fi

echo "=== Running headless Fabric Dedicated Server benchmark ($MC_VER) ==="
(
  cd "$GRADLE_ROOT"
  ./gradlew ":fabric:${MC_VER}:runServer" \
    --args="nogui" \
    -PconformanceJvmArgs="$JVM_ARGS" \
    --console=plain
)

if [[ ! -f "$OUT_JSON" ]]; then
  echo "ERROR: $OUT_JSON was not produced!" >&2
  exit 1
fi

REPORT_ARGS=("$OUT_JSON" "--out-md" "$OUT_MD")
if [[ -n "$COMPARE_BASELINE" ]]; then
  REPORT_ARGS+=("--baseline" "$COMPARE_BASELINE")
fi

echo "=== Generating Phase 3 Evaluation Report ==="
python3 "$ROOT_DIR/scripts/eval-report.py" "${REPORT_ARGS[@]}"

if [[ "$SAVE_BASELINE" -eq 1 ]]; then
  BASE_DIR="$ROOT_DIR/evaluation/baselines"
  mkdir -p "$BASE_DIR"
  cp "$OUT_JSON" "$BASE_DIR/${MC_VER}.json"
  cp "$OUT_MD" "$BASE_DIR/${MC_VER}.md"
  echo "=== Saved verified baseline to $BASE_DIR/${MC_VER}.{json,md} ==="
fi
