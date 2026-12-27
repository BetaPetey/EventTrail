#!/usr/bin/env bash
# One whole Linux server with EventTrail and SQLite, from the first start to the last check:
#   start -> READY -> Alex plays (place, break, open a chest, put 7 diamonds in, close it) -> look it up -> stop
#   start again -> READY -> look it up again -> give space back (purge + shrink) -> look it up again -> stop
# The job "arm" in .github/workflows/build.yml runs it with the jar that the first job built.
#
# The last line is always one of these three:
#   LINUX RUN OK: ...         only if every entry was found again after the restart, unchanged
#   LINUX RUN FAILED: ...     EventTrail didn't do what it should
#   LINUX RUN NOT DONE: ...   the run couldn't be finished; the reason says where it stopped
# Exit code: 0, 1 or 2, in that order.
#
# Settings (environment):
#   JAR, JAR_SHA256               our jar and the hash it must have
#   LIBRARIES                     the "libraries" folder of an installed NeoForge server (read only, copied), or
#   INSTALLER, INSTALLER_SHA256   NeoForge's own server installer, which downloads what a server needs
#   NEO                           the NeoForge version, 21.1.247 unless set
#   WORK                          a new, empty folder on the disk to be tested; the server runs there
#   OUT                           a new, empty folder for the logs and the result
#   KIT                           the folder with LinuxCheckMod.java and neoforge.mods.toml (default: this script's)
#   JAVA_HOME                     the Java to use; it has to be a JDK 21 (it also compiles the small test helper)
#   HEAP                          the server's memory, 1536M unless set
#   EULA                          has to be "true": whoever sets it agrees to Mojang's terms (aka.ms/MinecraftEULA)
#   PROBES=1                      two more short starts: without a UTF-8 language setting, and on the container's own
#                                 disk instead of a volume. They only report; they never change the verdict.
# "linux-run.sh selftest" checks the judging part alone, with made-up logs: no server, no Java.
set -u -o pipefail
umask 022
export LC_ALL=C.UTF-8 LANG=C.UTF-8

NEO="${NEO:-21.1.247}"
HEAP="${HEAP:-1536M}"
PROBES="${PROBES:-0}"
PID=""
LOG=""
MARK=0
REASON=""
FIRST_LOOK=first

say() { printf '%s\n' "$*"; if [ -n "${OUT:-}" ] && [ -d "${OUT:-}" ]; then printf '%s\n' "$*" >> "$OUT/RESULT.txt"; fi; }

# ---- the judging part (also run by "selftest") ----------------------------------------------------------------------

# rows LOG TAG: the entries one lookup showed, without their ages ("12s"), sorted
rows() {
  sed -e 's/\x1b\[[0-9;]*m//g' -e 's/\r$//' "$1" \
    | sed -n "s/^.*ETCHECK LOOK $2 | //p" | sed -nE 's/^[0-9]+[smhdw] (.+)$/\1/p' | LC_ALL=C sort
}

# wanted LOG: what the lookup must show, from the places where the helper says that Alex clicked
wanted() {
  local line stone slime chest
  line="$(grep -m1 'ETCHECK ACT DONE ' "$1" | sed -e 's/\x1b\[[0-9;]*m//g' -e 's/\r$//')"
  stone="$(printf '%s' "$line" | sed -nE 's/.* stone=(-?[0-9]+),(-?[0-9]+),(-?[0-9]+).*/\1 \2 \3/p')"
  slime="$(printf '%s' "$line" | sed -nE 's/.* slime=(-?[0-9]+),(-?[0-9]+),(-?[0-9]+).*/\1 \2 \3/p')"
  chest="$(printf '%s' "$line" | sed -nE 's/.* chest=(-?[0-9]+),(-?[0-9]+),(-?[0-9]+).*/\1 \2 \3/p')"
  if [ -z "$stone" ] || [ -z "$slime" ] || [ -z "$chest" ]; then return 1; fi
  printf '%s\n' "Alex placed Stone $stone" "Alex placed Slime Block $slime" "Alex placed Chest $chest" \
    "Alex broke Slime Block $slime" "Alex opened Chest $chest" "Alex added 7× Diamond to Chest $chest" \
    "Alex closed Chest $chest"
}

# check_look LOG TAG WANTED-FILE ROWS-FILE: one line per entry; REASON says what is wrong
check_look() {
  local line n missing=0 double=0 total=0
  REASON=""
  if ! grep -q "ETCHECK LOOK $2 END " "$1"; then
    REASON="the lookup \"$2\" gave no answer"
    say "  no answer to the lookup \"$2\""
    return 1
  fi
  rows "$1" "$2" > "$4"
  while IFS= read -r line; do
    total=$((total + 1))
    n="$(grep -Fxc -- "$line" "$4")"
    if [ "$n" -eq 0 ]; then missing=$((missing + 1)); say "  NOT FOUND: $line"
    elif [ "$n" -gt 1 ]; then double=$((double + 1)); say "  FOUND $n TIMES: $line"
    else say "  found: $line"; fi
  done < "$3"
  while IFS= read -r line; do
    if ! grep -Fxq -- "$line" "$3"; then say "  also there: $line"; fi
  done < "$4"
  if [ "$total" -eq 0 ]; then REASON="nothing to look for"; return 1; fi
  if [ "$missing" -gt 0 ]; then REASON="$missing of $total entries were NOT found"; return 1; fi
  if [ "$double" -gt 0 ]; then REASON="$double of $total entries are there more than once"; return 1; fi
  return 0
}

# same_rows ROWS-BEFORE ROWS-AFTER: nothing lost, added or changed in between
same_rows() {
  if cmp -s "$1" "$2"; then return 0; fi
  say "  before (<) and after (>):"
  diff "$1" "$2" | sed -n 's/^\([<>]\) /    \1 /p' | while IFS= read -r line; do say "$line"; done
  return 1
}

# judge LOG1 LOG2 DIR: the verdict about the entries from the two servers' logs; 0 good, 1 bad (REASON), 2 not testable
judge() {
  if [ -n "$(rows "$1" before)" ]; then REASON="entries of Alex were there before Alex did anything"; return 2; fi
  if ! wanted "$1" > "$3/wanted.txt"; then REASON="Alex's actions didn't all work, so there is nothing to look for"; return 2; fi
  say "First server, right after Alex played:"
  if ! check_look "$1" "$FIRST_LOOK" "$3/wanted.txt" "$3/rows-first.txt"; then REASON="$REASON before the restart"; return 1; fi
  say "Second server, after the restart:"
  if ! check_look "$2" again "$3/wanted.txt" "$3/rows-again.txt"; then REASON="$REASON again after the restart"; return 1; fi
  if ! same_rows "$3/rows-first.txt" "$3/rows-again.txt"; then REASON="the entries changed with the restart"; return 1; fi
  return 0
}

# ---- selftest -------------------------------------------------------------------------------------------------------

selftest() {
  local dir bad=0 all
  dir="$(mktemp -d)"
  all='Alex placed Stone 8 -60 8
Alex placed Slime Block 9 -60 8
Alex placed Chest 7 -60 8
Alex broke Slime Block 9 -60 8
Alex opened Chest 7 -60 8
Alex added 7× Diamond to Chest 7 -60 8
Alex closed Chest 7 -60 8'
  look() { # tag, age, rows
    local count=0 line
    while IFS= read -r line; do if [ -n "$line" ]; then count=$((count + 1)); fi; done <<< "$3"
    printf '[21:50:01] [Server thread/INFO] [etcheck/]: ETCHECK LOOK %s | %s results · Query: 3 ms\n' "$1" "$count"
    while IFS= read -r line; do
      if [ -n "$line" ]; then printf '[21:50:01] [Server thread/INFO] [etcheck/]: ETCHECK LOOK %s | %s %s\n' "$1" "$2" "$line"; fi
    done <<< "$3"
    printf '[21:50:01] [Server thread/INFO] [etcheck/]: ETCHECK LOOK %s END lines=9\n' "$1"
  }
  acted() { echo '[21:49:59] [Server thread/INFO] [etcheck/]: ETCHECK ACT DONE stone=8,-60,8 slime=9,-60,8 chest=7,-60,8'; }
  try() { # name, wanted code, wanted reason
    local code
    say "--- selftest: $1"
    REASON=""
    judge "$dir/1.log" "$dir/2.log" "$dir"
    code=$?
    if [ "$code" -eq "$2" ] && [ "$REASON" = "$3" ]; then say "    as it should be: code $code${REASON:+, \"$REASON\"}"
    else bad=$((bad + 1)); say "    WRONG: code $code, \"$REASON\"; it should be $2, \"$3\""; fi
  }
  good_first() { { look before 0s ''; acted; look first 4s "$all"; } > "$dir/1.log"; }

  good_first; look again 50s "$all" > "$dir/2.log"
  try "every entry is found again" 0 ""
  good_first; look again 50s '' > "$dir/2.log"
  try "nothing is found again" 1 "7 of 7 entries were NOT found again after the restart"
  good_first; look again 50s "$(printf '%s\n' "$all" | grep -v 'placed Stone')" > "$dir/2.log"
  try "one entry is lost" 1 "1 of 7 entries were NOT found again after the restart"
  good_first; look again 50s "$(printf '%s\n' "$all" 'Alex placed Stone 8 -60 8')" > "$dir/2.log"
  try "one entry is there twice" 1 "1 of 7 entries are there more than once again after the restart"
  good_first; look again 50s "$(printf '%s\n' "$all" | sed 's/7× Diamond/6× Diamond/')" > "$dir/2.log"
  try "a wrong number of diamonds" 1 "1 of 7 entries were NOT found again after the restart"
  good_first; look again 50s "$(printf '%s\n' "$all" | sed 's/Alex broke/Steve broke/')" > "$dir/2.log"
  try "a wrong player" 1 "1 of 7 entries were NOT found again after the restart"
  good_first; look again 50s "$(printf '%s\n' "$all" 'Alex broke Dirt 1 2 3')" > "$dir/2.log"
  try "an entry that nobody made" 1 "the entries changed with the restart"
  good_first; echo '[x] [etcheck/]: ETCHECK LOOK again FAILED: no results header within 900 ticks' > "$dir/2.log"
  try "the second lookup gives no answer" 1 "the lookup \"again\" gave no answer again after the restart"
  { look before 0s "$all"; acted; look first 4s "$all"; } > "$dir/1.log"; look again 50s "$all" > "$dir/2.log"
  try "old entries were already there" 2 "entries of Alex were there before Alex did anything"
  { look before 0s ''; echo '[x] [etcheck/]: ETCHECK ACT FAILED: the chest did not open'; } > "$dir/1.log"
  try "Alex's actions failed" 2 "Alex's actions didn't all work, so there is nothing to look for"
  rm -f "$dir/1.log" "$dir/2.log" "$dir/wanted.txt" "$dir/rows-first.txt" "$dir/rows-again.txt"
  rmdir "$dir"
  if [ "$bad" -eq 0 ]; then say "SELFTEST OK: 10 of 10"; return 0; fi
  say "SELFTEST FAILED: $bad of 10 are wrong"
  return 1
}

# class_path LIBRARIES NEO: the jars to compile the helper against, one per line, the classes the server really runs
# first. NeoForge's patched game classes come before the renamed game jar ("-srg"). The other game jars there ("slim",
# "unpacked", "extra") are left out: they hold a MinecraftServer too, but with scrambled method names.
class_path() {
  local base="$1/net/neoforged/neoforge/$2/neoforge-$2" game
  game="$(find "$1/net/minecraft/server" -name 'server-*-srg.jar' | LC_ALL=C sort)"
  if [ ! -f "$base-server.jar" ] || [ ! -f "$base-universal.jar" ]; then echo "NeoForge's own jars are missing: $base-..."; return 1; fi
  if [ -z "$game" ] || [ "$(printf '%s\n' "$game" | wc -l)" -ne 1 ]; then echo "expected one renamed game jar, found: ${game:-none}"; return 1; fi
  printf '%s\n' "$base-server.jar" "$base-universal.jar" "$game"
  find "$1" -name '*.jar' ! -path "$1/net/minecraft/server/*" ! -path "$1/net/neoforged/neoforge/$2/*" | LC_ALL=C sort
}

if [ "${1:-}" = "selftest" ]; then OUT=""; selftest; exit $?; fi
if [ "${1:-}" = "classpath" ]; then class_path "$2" "$NEO"; exit $?; fi # classpath LIBRARIES: only prints the list

# ---- the end --------------------------------------------------------------------------------------------------------

finish() { # code, text
  if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then kill -9 "$PID" 2>/dev/null; wait "$PID" 2>/dev/null; fi
  if [ -n "${OUT:-}" ] && [ -d "${OUT:-}" ]; then
    for run in 1 2 locale disk; do
      if [ -f "$OUT/run-$run.txt" ]; then
        grep -aE '(WARN|ERROR|FATAL).*eventtrail|eventtrail.*(WARN|ERROR|FATAL)' "$OUT/run-$run.txt" > "$OUT/run-$run.eventtrail-warnings.txt" || true
      fi
    done
    for run in 1 2; do
      if [ -s "$OUT/run-$run.eventtrail-warnings.txt" ]; then
        say "EventTrail's own warnings, server $run (the first 20):"
        while IFS= read -r line; do say "  $line"; done \
          < <(head -n 20 "$OUT/run-$run.eventtrail-warnings.txt" | sed -e 's/\x1b\[[0-9;]*m//g' -e 's/\r$//')
      fi
    done
  fi
  say ""
  say "Time: $SECONDS seconds in all."
  say "$2"
  exit "$1"
}
not_done() { finish 2 "LINUX RUN NOT DONE: $*"; }
failed() { finish 1 "LINUX RUN FAILED: $*"; }

# ---- what is needed -------------------------------------------------------------------------------------------------

KIT="${KIT:-$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)}"
for name in JAR JAR_SHA256 WORK OUT JAVA_HOME; do
  if [ -z "${!name:-}" ]; then echo "LINUX RUN NOT DONE: $name is not set"; exit 2; fi
done
mkdir -p "$WORK" "$OUT" || { echo "LINUX RUN NOT DONE: no folder to work in"; exit 2; }
if [ -n "$(ls -A "$WORK")" ] || [ -n "$(ls -A "$OUT")" ]; then echo "LINUX RUN NOT DONE: WORK or OUT is not empty"; exit 2; fi
JAVA="$JAVA_HOME/bin/java"
JAVAC="$JAVA_HOME/bin/javac"
JARTOOL="$JAVA_HOME/bin/jar"
SERVER="$WORK/server"
MOD="$(basename "$JAR")"

say "EventTrail on Linux with SQLite, $(date -u '+%Y-%m-%d %H:%M UTC')"
if [ "${EULA:-}" != true ]; then not_done "nobody agreed to Mojang's terms: the setting EULA isn't \"true\""; fi
for file in "$JAR" "$KIT/LinuxCheckMod.java" "$KIT/neoforge.mods.toml" "$JAVA" "$JAVAC" "$JARTOOL"; do
  if [ ! -f "$file" ]; then not_done "missing: $file"; fi
done
have="$(sha256sum "$JAR" | cut -d ' ' -f 1)"
if [ "$have" != "$JAR_SHA256" ]; then not_done "the jar isn't the expected one: $have instead of $JAR_SHA256"; fi

say "Machine: $(uname -m), kernel $(uname -r), $(sed -n 's/^PRETTY_NAME="\{0,1\}\([^"]*\)"\{0,1\}$/\1/p' /etc/os-release), $(nproc) processors"
say "Disk under the server: $(stat -f -c '%T (0x%t)' "$WORK")"
"$JAVA" -XshowSettings:properties -version > "$OUT/java.txt" 2>&1 || not_done "this Java doesn't start"
if ! grep -Eq '^ *java.specification.version = 21$' "$OUT/java.txt"; then not_done "this is not Java 21"; fi
say "Java: $(sed -nE 's/^ *(java.vendor.version|java.runtime.version|os.arch|sun.jnu.encoding) = (.*)$/\1 \2;/p' "$OUT/java.txt" | tr '\n' ' ')"
say "Jar: $MOD $have"
say "Helper source: $(sha256sum "$KIT/LinuxCheckMod.java" | cut -d ' ' -f 1)"

# ---- the server -----------------------------------------------------------------------------------------------------

mkdir -p "$SERVER/mods"
if [ -n "${LIBRARIES:-}" ]; then
  say "Server: NeoForge $NEO, libraries copied from an installed server (nothing downloaded)"
  cp -R "$LIBRARIES" "$SERVER/libraries" || not_done "the libraries could not be copied"
elif [ -n "${INSTALLER:-}" ]; then
  have="$(sha256sum "$INSTALLER" | cut -d ' ' -f 1)"
  if [ "$have" != "${INSTALLER_SHA256:-}" ]; then not_done "NeoForge's installer isn't the expected one: $have"; fi
  say "Server: NeoForge $NEO, from its own installer ($have)"
  (cd "$SERVER" && timeout 900 "$JAVA" -jar "$INSTALLER" --installServer "$SERVER") > "$OUT/installer.txt" 2>&1 \
    || not_done "NeoForge's installer failed (see installer.txt)"
else
  not_done "neither LIBRARIES nor INSTALLER is set"
fi
ARGS="libraries/net/neoforged/neoforge/$NEO/unix_args.txt"
if [ ! -f "$SERVER/$ARGS" ]; then not_done "no $ARGS in this server"; fi

cp "$JAR" "$SERVER/mods/$MOD" || not_done "the jar could not be copied"
have="$(sha256sum "$SERVER/mods/$MOD" | cut -d ' ' -f 1)"
if [ "$have" != "$JAR_SHA256" ]; then not_done "the copied jar has another hash: $have"; fi

# The helper is compiled here, by the Java that runs the server, against the server's own files.
mkdir -p "$WORK/helper/classes/META-INF"
class_path "$SERVER/libraries" "$NEO" > "$OUT/helper-classpath.txt" || not_done "$(cat "$OUT/helper-classpath.txt")"
if ! "$JAVAC" -proc:none -nowarn -encoding UTF-8 --release 21 -cp "$(tr '\n' ':' < "$OUT/helper-classpath.txt")" -d "$WORK/helper/classes" "$KIT/LinuxCheckMod.java" > "$OUT/helper-compile.txt" 2>&1; then
  not_done "the test helper didn't compile (see helper-compile.txt)"
fi
cp "$KIT/neoforge.mods.toml" "$WORK/helper/classes/META-INF/neoforge.mods.toml"
"$JARTOOL" --create --file "$SERVER/mods/etlinuxcheck-test-only.jar" -C "$WORK/helper/classes" . || not_done "the test helper could not be packed"
say "Test helper (ours, only for this run): etlinuxcheck-test-only.jar $(sha256sum "$SERVER/mods/etlinuxcheck-test-only.jar" | cut -d ' ' -f 1)"
say "Mods in the server: $(ls "$SERVER/mods" | tr '\n' ' ')"

echo "eula=$EULA" > "$SERVER/eula.txt"
printf '%s\n' "-Xms512M" "-Xmx$HEAP" "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" > "$SERVER/user_jvm_args.txt"
cat > "$SERVER/server.properties" <<'PROPERTIES'
online-mode=false
server-ip=127.0.0.1
server-port=25565
enable-rcon=false
enable-query=false
level-type=minecraft\:flat
generate-structures=false
spawn-monsters=false
spawn-animals=false
spawn-npcs=false
spawn-protection=0
view-distance=4
simulation-distance=4
max-tick-time=-1
motd=EventTrail Linux check
PROPERTIES

# start NAME [server arguments...]: starts the server with the console on file descriptor 9
start() {
  local name="$1" fifo="$WORK/console-$1"
  shift
  LOG="$OUT/run-$name.txt"
  : > "$LOG"
  MARK=0
  mkfifo "$fifo" || not_done "no console pipe"
  exec 9<>"$fifo"
  (cd "$SERVER" && exec "$JAVA" @user_jvm_args.txt "@$ARGS" nogui "$@" < "$fifo" >> "$LOG" 2>&1 9>&-) &
  PID=$!
}

# wait_for REGEX SECONDS: 0 it is there (after the last command), 1 the time is up, 2 the server is gone
wait_for() {
  local until=$((SECONDS + $2))
  while :; do
    if tail -n "+$((MARK + 1))" "$LOG" | grep -aEq -- "$1"; then return 0; fi
    if ! kill -0 "$PID" 2>/dev/null; then
      if tail -n "+$((MARK + 1))" "$LOG" | grep -aEq -- "$1"; then return 0; fi
      return 2
    fi
    if [ "$SECONDS" -ge "$until" ]; then return 1; fi
    sleep 1
  done
}
since() { tail -n "+$((MARK + 1))" "$LOG"; }
tell() { MARK="$(wc -l < "$LOG")"; printf '%s\n' "$1" >&9; }

READY='EventTrail runtime is READY using'
OFF='AUDIT LOGGING DISABLED'
UNCLEAN='EventTrail storage did not close cleanly|EventTrail .* service did not stop cleanly'

# up NAME: waits until the server runs and EventTrail is ready
up() {
  local began=$SECONDS
  wait_for 'Done \([0-9.]+s\)!' 300 || not_done "server $1 didn't finish its start (see run-$1.txt)"
  wait_for "$READY|$OFF" 60 || failed "EventTrail said neither READY nor why it is off at start $1"
  if grep -aq "$OFF" "$LOG"; then
    say "  $(grep -am1 "$OFF" "$LOG")"
    failed "EventTrail switched itself off at start $1"
  fi
  say "Start $1: $(grep -am1 "$READY" "$LOG" | sed 's/^.*EventTrail runtime/EventTrail runtime/') (after $((SECONDS - began)) seconds)"
}

look() { # tag
  tell "etcheck look $1"
  wait_for "ETCHECK LOOK $1 (END|FAILED)" 90 || not_done "the lookup \"$1\" never ended"
}

down() { # name
  local code
  tell "stop"
  local until=$((SECONDS + 120))
  while kill -0 "$PID" 2>/dev/null && [ "$SECONDS" -lt "$until" ]; do sleep 1; done
  if kill -0 "$PID" 2>/dev/null; then failed "server $1 didn't stop within 2 minutes"; fi
  wait "$PID"
  code=$?
  PID=""
  exec 9>&-
  if [ "$code" -ne 0 ]; then failed "server $1 ended with code $code"; fi
  if ! grep -aq 'EventTrail runtime stopped' "$LOG"; then failed "EventTrail didn't say that it stopped (server $1)"; fi
  if grep -aqE "$UNCLEAN" "$LOG"; then failed "server $1 didn't stop cleanly: $(grep -aoE -m1 "($UNCLEAN).*" "$LOG")"; fi
  say "Stop $1: clean. Files: $(cd "$SERVER/world/eventtrail" 2>/dev/null && ls -s --block-size=1K | sed 1d | tr -s ' ' | tr '\n' ',')"
}

# ---- first server ---------------------------------------------------------------------------------------------------

say ""
start 1
FIRST=$PID
up 1
look before
tell "etcheck act"
wait_for 'ETCHECK ACT (DONE|FAILED)' 60 || not_done "Alex's actions never ended"
if since | grep -aq 'ETCHECK ACT FAILED'; then not_done "$(since | grep -am1 'ETCHECK ACT FAILED' | sed 's/^.*ETCHECK/ETCHECK/')"; fi
sleep 5
look first
if [ "$(rows "$LOG" first | wc -l)" -lt 7 ]; then
  say "Fewer than 7 entries after 5 seconds; one more look in 10 seconds, and that one counts."
  sleep 10
  look second
  FIRST_LOOK=second
fi
tell "eventtrail status"
wait_for 'Pending writes' 15 || true
say "Status: $(since | grep -aE 'Recording:|Storage:|Commit-confirmed' | sed -e 's/^.*]: //' -e 's/§.//g' | tr '\n' ';')"
down 1

# ---- second server: a new process on the same world -----------------------------------------------------------------

say ""
start 2
if [ "$PID" = "$FIRST" ]; then not_done "the second server is the same process"; fi
up 2
look again
judge "$OUT/run-1.txt" "$OUT/run-2.txt" "$WORK"
case $? in
  0) say "All 7 entries were found again after the restart, unchanged." ;;
  1) failed "$REASON" ;;
  *) not_done "$REASON" ;;
esac

# One round of giving space back, as an admin does it at the console. No entry is older than a day here, so the purge
# deletes nothing; the shrink rewrites the whole database file (SQLite VACUUM).
say ""
ended=""
for attempt in 1 2 3 4 5 6; do
  tell "eventtrail purge 1"
  wait_for 'purge confirm 1|maintenance worker is not running' 15 || continue
  tell "eventtrail purge confirm 1"
  if wait_for 'ended: [0-9]+ records older than 1 days deleted|already waiting or running' 60; then
    ended="$(since | grep -aoE 'ended: [0-9]+ records older than 1 days deleted \([A-Z_]+\)' | head -n 1)"
  fi
  if [ -n "$ended" ]; then break; fi
  sleep 10
done
say "Purge: ${ended:-no result}"
if [ "$ended" != "ended: 0 records older than 1 days deleted (EXHAUSTED)" ]; then failed "the purge didn't end as it should"; fi
shrunk=""
for attempt in 1 2 3 4 5 6; do
  tell "eventtrail purge shrink"
  wait_for 'purge shrink confirm|will not start the shrink|already waiting or running|maintenance worker is not running' 60 || continue
  if since | grep -aq 'will not start the shrink'; then
    why="$(since | grep -aE 'will not start|It needs' | sed -e 's/^.*]: //' -e 's/§.//g' | tr '\n' ' ')"
    case "$why" in
      *'not enough free memory'* | *'not enough free disk space'*) not_done "the shrink had too little room or memory: $why" ;;
      *) failed "EventTrail refused the shrink: $why" ;;
    esac
  fi
  if since | grep -aq 'purge shrink confirm'; then
    tell "eventtrail purge shrink confirm"
    wait_for 'shrink requested by .* ended: ran=' 180 || failed "the shrink never ended"
    shrunk="$(since | grep -aoE 'ended: ran=.*$' | head -n 1)"
    break
  fi
  sleep 10
done
say "Shrink: ${shrunk:-no result}"
case "$shrunk" in
  "ended: ran=true"*) ;;
  *'not enough free memory'* | *'not enough free disk space'*) not_done "the shrink had too little room or memory: $shrunk" ;;
  *) failed "the shrink didn't run: ${shrunk:-no result}" ;;
esac
tell "eventtrail maintenance status"
wait_for 'Last EventTrail reclamation|Last timing' 15 || true
say "Upkeep: $(since | grep -aE 'EventTrail reclamation:|Reclamation capability:' | sed -e 's/^.*]: //' -e 's/§.//g' | tr '\n' ';')"
if grep -aq 'automatic reclamation initialization unavailable' "$OUT/run-1.txt" "$OUT/run-2.txt"; then
  if [ "$(uname -m)" = aarch64 ]; then
    say "Known on ARM: the SQLite file doesn't get smaller by itself (Known Limits)."
  else
    failed "EventTrail couldn't set up giving space back by itself"
  fi
fi
look after
say "Second server, after giving space back:"
if ! check_look "$OUT/run-2.txt" after "$WORK/wanted.txt" "$WORK/rows-after.txt"; then failed "$REASON after giving space back"; fi
if ! same_rows "$WORK/rows-again.txt" "$WORK/rows-after.txt"; then failed "the entries changed when space was given back"; fi
down 2
if grep -aq "$OFF" "$OUT/run-1.txt" "$OUT/run-2.txt"; then
  failed "EventTrail switched itself off while the server ran: $(grep -ah -m1 "$OFF" "$OUT/run-1.txt" "$OUT/run-2.txt" | head -n 1)"
fi

# ---- two short extra starts, only to know ---------------------------------------------------------------------------

probe() { # name, what, folder, server arguments...
  local name="$1" what="$2" folder="$3" answer
  shift 3
  start "$name" "$@"
  if wait_for "$READY|$OFF" 240; then answer="$(grep -aE -m1 "$READY|$OFF" "$LOG" | sed 's/^.*]: //')"; else answer="no answer"; fi
  say "Extra, $what ($(stat -f -c '%T' "$folder")): $answer"
  tell "stop"
  wait_for 'NEVER-THERE' 60
  if kill -0 "$PID" 2>/dev/null; then kill -9 "$PID"; fi
  wait "$PID" 2>/dev/null
  PID=""
  exec 9>&-
}
if [ "$PROBES" = "1" ]; then
  say ""
  export LC_ALL=C LANG=C
  probe locale "no UTF-8 language setting" "$WORK" --world world_plain
  export LC_ALL=C.UTF-8 LANG=C.UTF-8
  mkdir -p /tmp/etcheck-disk
  probe disk "world on /tmp instead" /tmp/etcheck-disk --universe /tmp/etcheck-disk
fi

finish 0 "LINUX RUN OK: 7 of 7 entries found again after the restart, and again after giving space back ($(uname -m), kernel $(uname -r), $(stat -f -c '%T' "$WORK"), jar $JAR_SHA256)"
