#!/usr/bin/env bash
set -euo pipefail

# Automated real-Mixin headless Fabric Dedicated Server conformance E2E runner.
# Usage: scripts/run-conformance.sh <mc-version>
#   Supported versions: 1.20.4 | 1.21.1 | 1.21.4 | 1.21.8 | 1.21.11 | 26.1.2 | 26.3 | 26.4.1

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <mc-version> (e.g. 1.21.11 or 26.4.1)" >&2
  exit 2
fi

MC_VER="$1"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DP_SRC="$ROOT_DIR/conformance/datapack"

case "$MC_VER" in
  1.20.4)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":26,"description":"MCF-JIT Semantic Conformance Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  1.21.1)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":48,"description":"MCF-JIT Semantic Conformance Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  1.21.4)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":61,"description":"MCF-JIT Semantic Conformance Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  1.21.8)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":81,"description":"MCF-JIT Semantic Conformance Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  1.21.11)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":94,"min_format":94,"max_format":94,"description":"MCF-JIT Semantic Conformance Suite"}}'
    REQUIRED_JAVA_MAJOR=21
    ;;
  26.1.2|26.3|26.4.1)
    GRADLE_ROOT="$ROOT_DIR/mc26"
    RUN_DIR="$ROOT_DIR/mc26/fabric/versions/$MC_VER/run"
    PACK_META='{"pack":{"pack_format":101,"min_format":94,"max_format":999,"description":"MCF-JIT Semantic Conformance Suite"}}'
    REQUIRED_JAVA_MAJOR=25
    ;;
  *)
    echo "Unsupported MC version: $MC_VER" >&2
    exit 2
    ;;
esac

if [[ -z "${JAVA_HOME:-}" ]]; then
  for cand in "${GRADLE_USER_HOME:-$HOME/.gradle}"/jdks/* /usr/lib/jvm/*; do
    if [[ -x "$cand/bin/java" ]]; then
      ver=$("$cand/bin/java" -version 2>&1 | head -n1 | sed -nE 's/.*"([0-9]+).*/\1/p')
      if [[ "$ver" == "$REQUIRED_JAVA_MAJOR" ]]; then
        export JAVA_HOME="$cand"
        break
      fi
    fi
  done
fi

echo "=== Preparing isolated real-Mixin headless conformance server for MC $MC_VER ==="
rm -rf "$RUN_DIR/world" "$RUN_DIR/conformance-result.json" "$RUN_DIR/logs"
mkdir -p "$RUN_DIR/world/datapacks/mcfjit_conformance"
cp -R "$DP_SRC/." "$RUN_DIR/world/datapacks/mcfjit_conformance/"
if [[ "$MC_VER" == 1.20.* ]]; then
  # MC 1.20.4 (pack_format 26) uses plural datapack folders and requires JSON array for BlockPredicate "blocks".
  mv "$RUN_DIR/world/datapacks/mcfjit_conformance/data/conf/function" \
     "$RUN_DIR/world/datapacks/mcfjit_conformance/data/conf/functions"
  mv "$RUN_DIR/world/datapacks/mcfjit_conformance/data/conf/predicate" \
     "$RUN_DIR/world/datapacks/mcfjit_conformance/data/conf/predicates"
  mv "$RUN_DIR/world/datapacks/mcfjit_conformance/data/conf/tags/function" \
     "$RUN_DIR/world/datapacks/mcfjit_conformance/data/conf/tags/functions"
  python3 - "$RUN_DIR/world/datapacks/mcfjit_conformance/data/conf/predicates" <<'PY'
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
  # and replaced minecraft:reference with direct Holder string references.
  python3 - "$RUN_DIR/world/datapacks/mcfjit_conformance/data/conf/predicate" <<'PY'
import glob, json, os, sys

def convert(node, top_level=False):
    if isinstance(node, list):
        return [convert(x, False) for x in node]
    if isinstance(node, dict):
        cond = node.get("condition")
        if cond == "minecraft:reference" and "name" in node:
            if top_level:
                return {"type": "minecraft:all_of", "terms": [node["name"]]}
            return node["name"]
        out = {}
        for k, v in node.items():
            nk = "type" if k == "condition" else k
            out[nk] = convert(v, False)
        return out
    return node

for p in glob.glob(os.path.join(sys.argv[1], "*.json")):
    base = os.path.basename(p)
    if base == "cyc_a.json":
        # MC 26.4+ VanillaRegistries.validateLootData hard-rejects cyclic predicates at load time.
        json.dump({"type": "minecraft:inverted", "term": "conf:ref_leaf"}, open(p, "w", encoding="utf-8"), indent=2)
        continue
    if base == "cyc_b.json":
        os.remove(p)
        continue
    data = json.load(open(p, "r", encoding="utf-8"))
    json.dump(convert(data, top_level=True), open(p, "w", encoding="utf-8"), indent=2)
PY
fi
printf '%s\n' "$PACK_META" > "$RUN_DIR/world/datapacks/mcfjit_conformance/pack.mcmeta"
printf 'eula=true\n' > "$RUN_DIR/eula.txt"
cat > "$RUN_DIR/server.properties" <<'EOF'
online-mode=false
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

CONFORMANCE_TIMEOUT_SEC="${CONFORMANCE_TIMEOUT_SEC:-600}"
echo "=== Booting Fabric Loom runServer (real Mixins + -Dmcfjit.verify=true + failFast, timeout=${CONFORMANCE_TIMEOUT_SEC}s) ==="
(
  cd "$GRADLE_ROOT"
  timeout --foreground "${CONFORMANCE_TIMEOUT_SEC}" \
    ./gradlew ":fabric:${MC_VER}:runServer" \
    --args="nogui" \
    -PconformanceJvmArgs="-Dmcfjit.conformance.run=true -Dmcfjit.verify=true -Dmcfjit.verify.failFast=true -Ddatapack_turbo.enableBenchAdv=true" \
    --console=plain
)

RESULT_FILE="$RUN_DIR/conformance-result.json"
if [[ ! -f "$RESULT_FILE" ]]; then
  echo "ERROR: $RESULT_FILE was not produced!" >&2
  exit 1
fi

echo "=== Conformance Result ($MC_VER) ==="
cat "$RESULT_FILE"

python3 - "$RESULT_FILE" "$RUN_DIR/logs/latest.log" <<'PY'
import json, sys, os

res_path, log_path = sys.argv[1], sys.argv[2]
with open(res_path, "r", encoding="utf-8") as f:
    data = json.load(f)

if data.get("status") != "PASS" or data.get("failureCount", 1) != 0:
    print("CONFORMANCE FAILED:", data.get("failures"), file=sys.stderr)
    sys.exit(1)

if os.path.exists(log_path):
    with open(log_path, "r", encoding="utf-8", errors="replace") as f:
        log = f.read()
    bad_markers = [
        "MixinApplyError",
        "InvalidInjectionException",
        "JIT execution error",
        "[mcf-jit VERIFY]",
    ]
    for marker in bad_markers:
        if marker in log:
            print(f"LOG AUDIT FAILED: found '{marker}' in {log_path}", file=sys.stderr)
            sys.exit(1)

print("LOG AUDIT & CONFORMANCE RESULT: 100% PASS!")
PY
