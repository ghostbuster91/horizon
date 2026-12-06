#!/usr/bin/env bash
# Builds the class-data-sharing archive `horizon` starts with: the classes a short editor
# and agent session loads, already parsed and verified, mapped in at startup instead of read
# out of the jars. It halves the startup of `horizon lsp`, `horizon mcp` and a one-shot
# `horizon mcp <tool>`.
#
#   cds-archive.sh <horizon launcher> <archive to write>
#
# Run at build time (derivation.nix), offline: the sessions talk to a port nothing listens
# on, so their requests fail, but the classes that make and fail them are loaded all the
# same. Each run records the classes it loaded; the lists are merged and dumped into one
# static archive, then checked by a run that may start only with it.
#
# The archive is tied to the exact JDK and the exact jars (path, size and modification
# time) it was dumped against. Nix gives both fixed paths, which is why the archive is
# made here and not by the launcher at runtime: a runtime archive has to be written
# somewhere, and the JVM keeps a broken one (a writer killed mid-dump) forever, silently.
set -euo pipefail

horizon=$1
archive=$2

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
lists=$work/lists
mkdir -p "$lists" "$work/home" "$work/config/horizon"

# Logged in to a Horizon on the discard port, which refuses every connection.
printf '{"http://127.0.0.1:9":"hzs_cds_training"}\n' > "$work/config/horizon/credentials"
export HOME=$work/home XDG_CONFIG_HOME=$work/config

# A checkout for the sessions to start in, so JGit's repository discovery is loaded too.
repo=$work/repo
git init -q "$repo"
git -C "$repo" remote add origin https://ghe.invalid/training/repo.git
git -C "$repo" -c user.name=training -c user.email=training@invalid \
  commit -q --allow-empty -m training
mkdir -p "$repo/src"
printf 'object Training\n' > "$repo/src/Training.scala"

# Each JVM writes its own list (%p is its pid); its stderr goes to a log shown on failure.
# A run named `may-fail` is one whose exit code reports the refused connection.
run() {
  local name=$1
  shift
  local status=0
  JDK_JAVA_OPTIONS="-XX:DumpLoadedClassList=$lists/%p.lst" \
    timeout 120 "$@" > "$work/$name.out" 2> "$work/$name.err" || status=$?
  if [[ $status -ne 0 && ( $name != may-fail* || $status -eq 124 ) ]]; then
    echo "cds-archive: the $name training run failed:" >&2
    cat "$work/$name.err" >&2
    return 1
  fi
}

lsp_message() { printf 'Content-Length: %d\r\n\r\n%s' "${#1}" "$1"; }
lsp_session() {
  local file="file://$repo/src/Training.scala"
  lsp_message '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":null,"rootUri":"file://'"$repo"'","capabilities":{}}}'
  lsp_message '{"jsonrpc":"2.0","method":"initialized","params":{}}'
  lsp_message '{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"'"$file"'","languageId":"scala","version":1,"text":"object Training\n"}}}'
  lsp_message '{"jsonrpc":"2.0","id":2,"method":"textDocument/hover","params":{"textDocument":{"uri":"'"$file"'"},"position":{"line":0,"character":8}}}'
  lsp_message '{"jsonrpc":"2.0","id":3,"method":"textDocument/definition","params":{"textDocument":{"uri":"'"$file"'"},"position":{"line":0,"character":8}}}'
  lsp_message '{"jsonrpc":"2.0","id":4,"method":"workspace/symbol","params":{"query":"Training"}}'
  sleep 2
  lsp_message '{"jsonrpc":"2.0","id":5,"method":"shutdown"}'
  lsp_message '{"jsonrpc":"2.0","method":"exit"}'
}

mcp_session() {
  echo '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"cds-training","version":"1"}}}'
  echo '{"jsonrpc":"2.0","method":"notifications/initialized"}'
  echo '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
  echo '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search_symbols","arguments":{"query":"Training"}}}'
  sleep 2
}

cd "$repo"
run help "$horizon" --help
run lsp "$horizon" lsp < <(lsp_session)
run mcp "$horizon" mcp < <(mcp_session)
run may-fail-mcp-call "$horizon" mcp search_symbols Training
cd /

# The lists' ids are per-JVM; nothing here refers to them (they serve classes from custom
# loaders, which `source:` marks), so drop them and keep each line's first occurrence.
if grep -q 'source:' "$lists"/*.lst; then
  echo "cds-archive: a class list names a custom-loader class; merging would break its ids" >&2
  exit 1
fi
cat "$lists"/*.lst | grep -v '^#' | sed -E 's/ id: [0-9]+$//' | awk '!seen[$0]++' \
  > "$work/classes.lst"

JDK_JAVA_OPTIONS="-Xshare:dump -XX:SharedClassListFile=$work/classes.lst -XX:SharedArchiveFile=$archive -Xlog:cds=error" \
  "$horizon" > "$work/dump.log" 2>&1 || {
  cat "$work/dump.log" >&2
  exit 1
}

# -Xshare:on refuses to start rather than run without the archive.
JDK_JAVA_OPTIONS="-Xshare:on -XX:SharedArchiveFile=$archive" "$horizon" --help > /dev/null 2>&1 || {
  echo "cds-archive: horizon does not start with the archive it was dumped with:" >&2
  JDK_JAVA_OPTIONS="-Xshare:on -XX:SharedArchiveFile=$archive -Xlog:cds" "$horizon" --help >&2 || true
  exit 1
}
