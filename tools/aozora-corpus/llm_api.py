"""OpenAI 互換の API を直接呼んで、文に読みを付ける・読みを直す（llm.py の opencode 経由より速い）。

    python llm_api.py blind|fix|diff <入力.jsonl> <出力.jsonl> --base-url URL --model NAME [--jobs 32] [--chunk 25]

- blind：読みを一から付ける。fix：今の読み（入力の reading）を見せ、全文の読みを出させる（誤りがあれば直す）
- diff：今の読みを見せ、誤りのある文だけを直した読みで出させる（出さなかった文は今の読みのまま。出力が少なく速い）
                      [--extra '{"reasoning_effort": "low"}']

- 入力・出力・読みの決まりは llm.py と同じ（RULES など）
- API キーは環境変数 LLM_API_KEY か、ファイル ~/.config/aozora-corpus/api_key（1行）から読む。キーを引数やリポジトリに書かない
- --extra は、要求の本文に足す JSON（思考の量の指定など。プロバイダーによって名前が違う）
  例：OpenCode Go の DeepSeek  --base-url https://opencode.ai/inference/go/openai/v1 --model deepseek-v4.1-flash
        --extra '{"thinking": {"type": "disabled"}}'（思考なし。"reasoning_effort": "low" で少なめ）
      DeepSeek  --base-url https://api.deepseek.com --model deepseek-chat
      Z.ai/GLM  --base-url https://api.z.ai/api/paas/v4 --model glm-5.3 --extra '{"thinking": {"type": "disabled"}}'
- 返事の形がおかしい・読みに漢字が残るときは2回までやり直す（llm.py と同じ）
"""
import argparse
import concurrent.futures
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from llm import FIX_NOTE, OUTPUT, RULES, has_kanji, parse

KEY_FILE = Path.home() / ".config" / "aozora-corpus" / "api_key"


DIFF_NOTE = """- 各行の reading は機械が付けた読みで、誤りを含むことがあります
出力：reading に1か所でも誤りのある文だけについて、1行に1つ {"i": 番号, "reading": "直した読み全体"} という JSON を出力してください。
誤りのない文は出力しないでください（全部正しければ何も出力しない）。説明・前置き・コードブロックは書かないでください。"""


def clean(reading, text):
    """返ってきた読みの後始末：カタカナ（ヴ・小さい字も）をひらがなに、本文にない空白を消す"""
    reading = "".join(chr(ord(c) - 0x60) if "ァ" <= c <= "ヶ" else c for c in reading)
    if " " not in text and "　" not in text:
        reading = reading.replace(" ", "").replace("　", "")
    return reading


def api_key():
    key = os.environ.get("LLM_API_KEY")
    if not key and KEY_FILE.exists():
        key = KEY_FILE.read_text(encoding="utf-8").strip()
    if not key:
        sys.exit(f"API キーがない：環境変数 LLM_API_KEY か {KEY_FILE} に置く")
    return key


def chat(base_url, key, model, system, user, extra, timeout=300, session=None):
    body = {"model": model, "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
            "temperature": 0}
    body.update(extra)
    req = urllib.request.Request(base_url.rstrip("/") + "/chat/completions", data=json.dumps(body).encode(),
                                 headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json",
                                          # Python の既定の User-Agent は弾かれる（403）
                                          "User-Agent": "aozora-reading-corpus/0.1",
                                          # OpenCode Go はこの見出しがないと受け付けない（要求をまとめて振り分けるため）
                                          "x-opencode-session": session or f"aozora-{uuid.uuid4()}"})
    for attempt in range(5):
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                d = json.loads(r.read())
            return d["choices"][0]["message"].get("content") or "", d.get("usage", {})
        except urllib.error.HTTPError as e:
            if e.code in (429, 500, 502, 503, 504) and attempt < 4:
                # 断られて待った回数を数えられるように残す（並列数を決める目安）
                print(f"retry: HTTP {e.code}", file=sys.stderr, flush=True)
                time.sleep(5 * (attempt + 1))
                continue
            raise
        except (urllib.error.URLError, TimeoutError):
            if attempt < 4:
                time.sleep(5 * (attempt + 1))
                continue
            raise
    return "", {}


def run_chunk(a, key, extra, recs):
    lines = []
    for i, r in enumerate(recs):
        item = {"i": i, "text": r["text"]}
        if r.get("left"):
            item["left"] = r["left"]
        if r.get("ruby"):
            item["ruby"] = [x[:3] for x in r["ruby"]]
        if a.mode in ("fix", "diff"):
            item["reading"] = r["reading"]
        lines.append(json.dumps(item, ensure_ascii=False))
    if a.mode == "diff":
        system = RULES + "\n" + DIFF_NOTE
    else:
        system = RULES + ("\n" + FIX_NOTE if a.mode == "fix" else "") + "\n" + OUTPUT
    user = "\n".join(lines)
    result, todo, usage = {}, list(range(len(recs))), {"prompt": 0, "completion": 0}
    session = f"aozora-{uuid.uuid4()}"
    for _ in range(3):
        if not todo:
            break
        try:
            text, u = chat(a.base_url, key, a.model, system, user, extra, session=session)
        except Exception as e:  # noqa: BLE001  1回の失敗で全体を止めない
            print(f"error: {type(e).__name__}: {e}"[:200], file=sys.stderr, flush=True)
            continue
        usage["prompt"] += u.get("prompt_tokens", 0)
        usage["completion"] += u.get("completion_tokens", 0)
        got = {i: clean(r, recs[i]["text"]) for i, r in parse(text, len(recs)).items() if 0 <= i < len(recs)}
        if a.mode == "diff":
            # 出てこなかった文は今の読みのまま（誤りなし）。出てきた文は、形がよければ直した読みを使う
            for i in list(todo):
                r = got.get(i)
                if i in got and r and not has_kanji(r):
                    result[i] = r
                elif i not in got:
                    result[i] = recs[i]["reading"]
                else:
                    continue
                todo.remove(i)
            break
        for i in list(todo):
            r = got.get(i)
            if r and not has_kanji(r):
                result[i] = r
                todo.remove(i)
    out = []
    for i, rec in enumerate(recs):
        if i in result:
            out.append({"id": rec["id"], "reading": result[i]})
        elif a.mode in ("fix", "diff"):
            out.append({"id": rec["id"], "reading": rec["reading"], "kept": True})
    return out, len(todo), usage


def main():
    p = argparse.ArgumentParser()
    p.add_argument("mode", choices=["blind", "fix", "diff"])
    p.add_argument("input")
    p.add_argument("output")
    p.add_argument("--base-url", required=True)
    p.add_argument("--model", required=True)
    p.add_argument("--chunk", type=int, default=25)
    p.add_argument("--jobs", type=int, default=32)
    p.add_argument("--extra", default="{}")
    a = p.parse_args()
    key = api_key()
    extra = json.loads(a.extra)
    recs = [json.loads(l) for l in open(a.input, encoding="utf-8")]
    chunks = [recs[i:i + a.chunk] for i in range(0, len(recs), a.chunk)]
    results = [None] * len(chunks)
    failed, tokens, t0 = 0, {"prompt": 0, "completion": 0}, time.time()
    with concurrent.futures.ThreadPoolExecutor(a.jobs) as ex:
        futs = {ex.submit(run_chunk, a, key, extra, c): k for k, c in enumerate(chunks)}
        for done, f in enumerate(concurrent.futures.as_completed(futs), 1):
            results[futs[f]], bad, u = f.result()
            failed += bad
            for k in tokens:
                tokens[k] += u[k]
            if done % 10 == 0 or done == len(chunks):
                print(f"chunk {done}/{len(chunks)} failed={failed} tokens={tokens} {time.time() - t0:.0f}s",
                      file=sys.stderr, flush=True)
    with open(a.output, "w", encoding="utf-8") as f:
        for r in results:
            for x in r:
                f.write(json.dumps(x, ensure_ascii=False) + "\n")
    print(f"wrote {sum(len(r) for r in results)} / {len(recs)}  failed {failed}  tokens {tokens}  {time.time() - t0:.0f}s")


if __name__ == "__main__":
    sys.exit(main())
