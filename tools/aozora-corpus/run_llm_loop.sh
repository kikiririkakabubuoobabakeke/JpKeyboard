#!/bin/bash
# 手元の比較（vote.py batch）が済んだ作品から順に、言語モデルに読ませる（llm_pass.py）。
# 比較が全部終わり、読ませる文がなくなったら終わる。止めても、もう一度動かせば続きから。
#   nohup tools/aozora-corpus/run_llm_loop.sh > data/aozora/logs/llm.log 2>&1 &
# 並列数は JOBS で変えられる（初期値 64。128 では断られる（429）ばかりで速くならなかった）。
# 1周ぶんの出力は、断られた記録（retry: HTTP 429）も含めて logs/llm-run.log にその場で書く。
cd "$(dirname "$0")"
B=../../data/aozora/batches
JOBS=${JOBS:-64}
RUNLOG=../../data/aozora/logs/llm-run.log
while true; do
  out=$(python3 -I llm_pass.py $(ls $B/batch-*.txt | head -10) --jobs "$JOBS" --chunk 20 2>&1 | tee "$RUNLOG" \
        | grep -v -e "^error: HTTPError: HTTP Error 429" -e "^retry: ")
  echo "$out" | tail -3
  n=$(echo "$out" | grep -o "sentences to read: [0-9]*" | grep -o "[0-9]*$")
  if [ "${n:-0}" = "0" ] && ! pgrep -f "vote.py batch" > /dev/null; then
    echo "done $(date)"
    break
  fi
  # 読む文が少ないうちは、比較が進むのを少し待つ
  if [ "${n:-0}" -lt 2000 ]; then sleep 120; fi
done
