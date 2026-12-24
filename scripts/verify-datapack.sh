#!/usr/bin/env bash
set -euo pipefail

# Arbitrary Datapack Parity Verifier (Vanilla OFF vs MCF-JIT+Turbo ON)
# Supports ANY .zip or directory datapack, optional existing world save, optional tick-buffered
# player input replay trace (or synthetic fuzzed player trace), and 2x-Vanilla RNG auto-masking.
#
# Usage:
#   scripts/verify-datapack.sh <mc-version> <datapack-path> [options]
#
# Options:
#   --datapack <path>          Add another datapack (.zip or dir); repeatable
#   --world <dir>              Clone an existing world directory instead of creating a flat world
#   --ticks <N>                Number of simulation ticks to run (default: 40)
#   --fn <ns:path>             Run `function <ns:path>` every tick (convenience for --tick-cmd)
#   --setup-cmd "<cmd;...>"    Semicolon-separated setup commands executed once after chunk load
#   --tick-cmd "<cmd;...>"     Semicolon-separated commands executed every tick
#   --end-cmd "<cmd;...>"      Semicolon-separated commands executed after simulation ticks
#   --replay <trace.jsonl>     Replay tick-buffered player input trace in lockstep on both servers
#   --fuzz-player-seed <N>     Auto-generate a deterministic N-seed fake-player input trace & replay it
#   --auto-mask-rng            Run Vanilla twice to automatically mask inherently non-deterministic keys
#   --compare-turbo            Also verify standalone Datapack Turbo (JIT OFF + Turbo ON)
#   --require-jit              Fail if JIT compiles 0 functions / 0 JIT entries
#   --keep-gamerules           Do not override daylight/weather/mobSpawning gamerules

if [[ $# -lt 2 ]]; then
  echo "Usage: $0 <mc-version> <datapack-path> [options]" >&2
  exit 2
fi

MC_VER="$1"
shift
DATAPACKS=("$1")
shift

WORLD_SRC=""
TICKS=40
SETUP_CMDS=""
TICK_CMDS=""
END_CMDS=""
REPLAY_FILE=""
FUZZ_PLAYER_SEED=""
AUTO_MASK_RNG=false
COMPARE_TURBO=false
REQUIRE_JIT=false
KEEP_GAMERULES=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --datapack) DATAPACKS+=("$2"); shift 2 ;;
    --world) WORLD_SRC="$2"; shift 2 ;;
    --ticks) TICKS="$2"; shift 2 ;;
    --fn)
      if [[ -n "$TICK_CMDS" ]]; then TICK_CMDS="${TICK_CMDS};function $2"; else TICK_CMDS="function $2"; fi
      shift 2 ;;
    --setup-cmd)
      if [[ -n "$SETUP_CMDS" ]]; then SETUP_CMDS="${SETUP_CMDS};$2"; else SETUP_CMDS="$2"; fi
      shift 2 ;;
    --tick-cmd)
      if [[ -n "$TICK_CMDS" ]]; then TICK_CMDS="${TICK_CMDS};$2"; else TICK_CMDS="$2"; fi
      shift 2 ;;
    --end-cmd)
      if [[ -n "$END_CMDS" ]]; then END_CMDS="${END_CMDS};$2"; else END_CMDS="$2"; fi
      shift 2 ;;
    --replay) REPLAY_FILE="$2"; shift 2 ;;
    --fuzz-player-seed) FUZZ_PLAYER_SEED="$2"; shift 2 ;;
    --auto-mask-rng) AUTO_MASK_RNG=true; shift ;;
    --compare-turbo) COMPARE_TURBO=true; shift ;;
    --require-jit) REQUIRE_JIT=true; shift ;;
    --keep-gamerules) KEEP_GAMERULES=true; shift ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

case "$MC_VER" in
  1.20.4|1.21.1|1.21.4|1.21.8|1.21.11)
    GRADLE_ROOT="$ROOT_DIR"
    RUN_DIR="$ROOT_DIR/fabric/versions/$MC_VER/run"
    REQUIRED_JAVA_MAJOR=21
    ;;
  26.1.2|26.3|26.4.1)
    GRADLE_ROOT="$ROOT_DIR/mc26"
    RUN_DIR="$ROOT_DIR/mc26/fabric/versions/$MC_VER/run"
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

WORK_TMP="$(mktemp -d "${TMPDIR:-/tmp}/mcfjit-verify-${MC_VER}-XXXXXX")"
trap 'rm -rf "$WORK_TMP"' EXIT

if [[ -n "$REPLAY_FILE" ]]; then
  if [[ "$REPLAY_FILE" != tcp-listen://* ]]; then
    if [[ ! -f "$REPLAY_FILE" ]]; then
      echo "ERROR: replay file not found: $REPLAY_FILE" >&2
      exit 2
    fi
    REPLAY_FILE="$(python3 -c 'import os, sys; print(os.path.abspath(sys.argv[1]))' "$REPLAY_FILE")"
  fi
fi

if [[ -n "$FUZZ_PLAYER_SEED" && -z "$REPLAY_FILE" ]]; then
  REPLAY_FILE="$WORK_TMP/fuzz-player-trace.jsonl"
  python3 - "$FUZZ_PLAYER_SEED" "$TICKS" "$REPLAY_FILE" <<'PY'
import json, random, sys
seed, ticks, out_path = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
rng = random.Random(seed)
items = ["minecraft:stone", "minecraft:apple", "minecraft:diamond_sword", "minecraft:stick", "minecraft:torch"]
with open(out_path, "w", encoding="utf-8") as f:
    f.write(json.dumps({"tick": 0, "kind": "join", "player": "fuzz_bot", "x": 0.5, "y": 64.0, "z": 0.5, "yaw": 0.0, "pitch": 0.0}) + "\n")
    for it in items[:3]:
        f.write(json.dumps({"tick": 0, "kind": "give", "player": "fuzz_bot", "item": it, "count": 4}) + "\n")
    x, y, z = 0.5, 64.0, 0.5
    for t in range(1, ticks):
        x = max(-10.0, min(10.0, x + rng.uniform(-0.8, 0.8)))
        z = max(-10.0, min(10.0, z + rng.uniform(-0.8, 0.8)))
        yaw = round(rng.uniform(-180.0, 180.0), 2)
        pitch = round(rng.uniform(-45.0, 45.0), 2)
        f.write(json.dumps({
            "tick": t, "kind": "move", "player": "fuzz_bot",
            "x": round(x, 4), "y": y, "z": round(z, 4),
            "yaw": yaw, "pitch": pitch,
            "sneak": rng.random() < 0.25, "sprint": rng.random() < 0.25
        }) + "\n")
        if t % 5 == 0:
            f.write(json.dumps({"tick": t, "kind": "slot", "player": "fuzz_bot", "slot": rng.randint(0, 8)}) + "\n")
        if t % 7 == 0:
            f.write(json.dumps({"tick": t, "kind": "use_item", "player": "fuzz_bot", "hand": "MAIN_HAND"}) + "\n")
        if t % 11 == 0:
            f.write(json.dumps({"tick": t, "kind": "attack_nearest", "player": "fuzz_bot", "radius": 6.0}) + "\n")
        f.write(json.dumps({"tick": t, "kind": "end_tick"}) + "\n")
PY
  echo "=== Generated deterministic fake-player trace (seed=$FUZZ_PLAYER_SEED, ticks=$TICKS) ==="
fi

stage_run_dir() {
  rm -rf "$RUN_DIR/world" "$RUN_DIR/logs"
  mkdir -p "$RUN_DIR/world/datapacks"
  if [[ -n "$WORLD_SRC" ]]; then
    cp -R "$WORLD_SRC/." "$RUN_DIR/world/"
    mkdir -p "$RUN_DIR/world/datapacks"
  fi
  local idx=0
  for dp in "${DATAPACKS[@]}"; do
    idx=$((idx + 1))
    if [[ -d "$dp" ]]; then
      local base="$(basename "$dp")"
      mkdir -p "$RUN_DIR/world/datapacks/${idx}_${base}"
      cp -R "$dp/." "$RUN_DIR/world/datapacks/${idx}_${base}/"
    elif [[ -f "$dp" ]]; then
      cp "$dp" "$RUN_DIR/world/datapacks/"
    else
      echo "ERROR: datapack not found: $dp" >&2
      exit 2
    fi
  done
  printf 'eula=true\n' > "$RUN_DIR/eula.txt"
  cat > "$RUN_DIR/server.properties" <<'EOF'
online-mode=false
level-name=world
level-seed=123456789
level-type=minecraft\:flat
generate-structures=false
spawn-protection=0
difficulty=peaceful
spawn-monsters=false
spawn-animals=false
spawn-npcs=false
max-tick-time=-1
pause-when-empty-seconds=0
server-port=0
enable-status=false
EOF
}

run_single_mode() {
  local mode="$1"
  local out_json="$2"
  echo "=== Running isolated headless server [$mode] (MC $MC_VER, ticks=$TICKS) ==="
  stage_run_dir

  local jvm_args="-Dmcfjit.verify.run=true -Dmcfjit.verify.mode=${mode} -Dmcfjit.verify.ticks=${TICKS} -Dmcfjit.verify.out=${out_json}"
  if [[ "$mode" != "vanilla" ]]; then
    jvm_args="${jvm_args} -Dmcfjit.verify=true -Dmcfjit.verify.failFast=true"
  fi
  if [[ "$KEEP_GAMERULES" == "true" ]]; then
    jvm_args="${jvm_args} -Dmcfjit.verify.keepGamerules=true"
  fi
  if [[ -n "$REPLAY_FILE" ]]; then
    jvm_args="${jvm_args} -Dmcfjit.replay.play=${REPLAY_FILE}"
  fi
  # Pass command strings via base-safe property files if they contain spaces!
  # Because Gradle -PconformanceJvmArgs splits on spaces, we support space-free paths or encode spaces cleanly via temp files if needed.
  local setup_prop=""
  local tick_prop=""
  local end_prop=""
  if [[ -n "$SETUP_CMDS" ]]; then
    setup_prop="-Dmcfjit.verify.setupCmdsFile=$WORK_TMP/setup.cmds"
    printf '%s\n' "$SETUP_CMDS" > "$WORK_TMP/setup.cmds"
  fi
  if [[ -n "$TICK_CMDS" ]]; then
    tick_prop="-Dmcfjit.verify.tickCmdsFile=$WORK_TMP/tick.cmds"
    printf '%s\n' "$TICK_CMDS" > "$WORK_TMP/tick.cmds"
  fi
  if [[ -n "$END_CMDS" ]]; then
    end_prop="-Dmcfjit.verify.endCmdsFile=$WORK_TMP/end.cmds"
    printf '%s\n' "$END_CMDS" > "$WORK_TMP/end.cmds"
  fi
  jvm_args="${jvm_args} ${setup_prop} ${tick_prop} ${end_prop}"

  (
    cd "$GRADLE_ROOT"
    ./gradlew ":fabric:${MC_VER}:runServer" \
      --args="nogui" \
      -PconformanceJvmArgs="${jvm_args}" \
      --console=plain
  )

  if [[ ! -f "$out_json" ]]; then
    echo "ERROR: Snapshot not produced at $out_json" >&2
    exit 1
  fi
  if [[ "$mode" != "vanilla" && -f "$RUN_DIR/logs/latest.log" ]]; then
    for bad in "MixinApplyError" "InvalidInjectionException" "JIT execution error" "[mcf-jit VERIFY]"; do
      if grep -qF "$bad" "$RUN_DIR/logs/latest.log"; then
        echo "LOG AUDIT FAILED ($mode): found '$bad' in $RUN_DIR/logs/latest.log" >&2
        exit 1
      fi
    done
  fi
}

VAN1="$WORK_TMP/vanilla1.json"
VAN2="$WORK_TMP/vanilla2.json"
TURBO="$WORK_TMP/turbo.json"
JIT="$WORK_TMP/jit.json"

run_single_mode "vanilla" "$VAN1"

DIFF_EXTRA=()
if [[ "$AUTO_MASK_RNG" == "true" ]]; then
  run_single_mode "vanilla" "$VAN2"
  DIFF_EXTRA+=(--vanilla2 "$VAN2")
fi

if [[ "$COMPARE_TURBO" == "true" ]]; then
  run_single_mode "turbo" "$TURBO"
  echo "--- Comparing Standalone Datapack Turbo vs Vanilla ---"
  python3 "$ROOT_DIR/scripts/diff-world-snapshots.py" "$VAN1" "$TURBO" "${DIFF_EXTRA[@]}"
fi

run_single_mode "jit" "$JIT"
if [[ "$REQUIRE_JIT" == "true" ]]; then
  DIFF_EXTRA+=(--require-jit-activity)
fi
echo "--- Comparing MCF-JIT + Datapack Turbo vs Vanilla ---"
python3 "$ROOT_DIR/scripts/diff-world-snapshots.py" "$VAN1" "$JIT" "${DIFF_EXTRA[@]}"
