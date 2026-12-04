#!/usr/bin/env bash
# Usage: GH_TOKEN=xxxx ./push.sh USERNAME REPO
set -euo pipefail
U=$1; R=$2
curl -fsS -H "Authorization: Bearer $GH_TOKEN" -d "{\"name\":\"$R\",\"private\":false}" https://api.github.com/user/repos >/dev/null || true
git init -q -b main; git add -A; git commit -qm "Dubber" || true
git remote remove origin 2>/dev/null || true
git remote add origin "https://x-access-token:$GH_TOKEN@github.com/$U/$R.git"
git push -u origin main --force
echo "Direct link (after build finishes, ~10 min): https://github.com/$U/$R/releases/download/latest/Dubber.apk"
