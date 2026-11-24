#!/bin/bash
# A の文（DeepSeek まで一致した文）に、申告の段（flag_pass.py）をかける。読みの段（run_llm_loop.sh）と並べて動かしてよい
# （処理量の上限は分け合う）。読みの段が終わり、申告を取る文がなくなったら終わる。止めても、もう一度動かせば続きから。
#   nohup tools/aozora-corpus/run_flag_loop.sh > data/aozora/logs/flag.log 2>&1 &
# 並列数は JOBS（初期値 24）。1周ぶんの出力は logs/flag-run.log にその場で書く。
cd "$(dirname "$0")"
B=../../data/aozora/batches
JOBS=${JOBS:-24}
RUNLOG=../../data/aozora/logs/flag-run.log
while true; do
  out=$(python3 -I flag_pass.py $(ls $B/batch-*.txt | head -10) --jobs "$JOBS" --chunk 20 2>&1 | tee "$RUNLOG" \
        | grep -v -e "^error: " -e "^retry: ")
  echo "$out" | tail -3
  n=$(echo "$out" | grep -o "sentences to read: [0-9]*" | grep -o "[0-9]*$")
  if [ "${n:-0}" = "0" ] && ! pgrep -f "run_llm_loop.sh" > /dev/null; then
    echo "done $(date)"
    break
  fi
  # 申告を取る文が少ないうちは、読みの段が進むのを待つ
  if [ "${n:-0}" -lt 2000 ]; then sleep 300; fi
done
