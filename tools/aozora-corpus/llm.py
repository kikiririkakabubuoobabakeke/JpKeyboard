"""opencode 経由の言語モデル（初期値 DeepSeek V4.1 Flash）で、文に読みを付ける・読みを直す。

    python llm.py blind <入力.jsonl> <出力.jsonl>   読みを一から付ける（今の読みは見せない。評価用の正解づくり）
    python llm.py fix   <入力.jsonl> <出力.jsonl>   今の読み（入力の reading）を見せて、誤りがあれば直させる

入力は1行1文の JSON（id, text, ruby（あれば）, left（あれば）, reading（fix のとき））。
出力は {"id": ..., "reading": ...}。返事の形がおかしい・読みに漢字が残るときは2回までやり直し、だめなら fix は今の読みのまま、
blind は書かない。--chunk 文ずつまとめて1回で頼み、--jobs 本を並べて動かす。
opencode-cli の場所は環境変数 OPENCODE_CLI で変えられる。
"""
import argparse
import concurrent.futures
import json
import os
import re
import subprocess
import sys
import tempfile

CLI = os.environ.get("OPENCODE_CLI", "/Users/sasa/Library/Application Support/ai.opencode.desktop/cli/2.2.5-arm64/opencode-cli")

RULES = """各行の JSON の text を、いまの人がかな漢字変換で打つときの読み（ひらがな）にしてください。
規則：
- 漢字は、その文脈での今の標準的な読み（額に汗 → ひたいにあせ、金額 → きんがく、体中 → からだじゅう、行った は文脈で いった／おこなった）
- ruby があれば、text[始め:終わり] の部分はその読みにする（作者が付けた読み。旧仮名でもそのまま）
- 助詞の「は」「へ」「を」は は・へ・を と書く（わ・え・お にしない）。長音は表記どおりのかな（おとうさん、こおり）
- カタカナの語はひらがなにする（ランプ → らんぷ。長音符 ー はそのまま）
- 漢数字は位どおりに読む（三千 → さんぜん、二日 → ふつか、三本 → さんぼん、一つ → ひとつ）
- 数字・英字は打つとおり半角にする（１９２０ → 1920、ＡＢＣ → ABC）
- 句読点・括弧・記号（、。「」――…）は本文の字をそのまま残す。空白も残す
- くり返し記号は読む（時々 → ときどき、ことゝ → ことと）
- 人名・地名でルビがないものは、いちばんありそうな読みにする
- left は直前の文（文脈を知るためだけ。読みは付けない）"""

FIX_NOTE = """- reading は機械が付けた読みで、誤りを含むことがあります。正しければそのまま、1か所でも誤りがあれば直した読み全体を出してください"""

OUTPUT = """出力：入力と同じ順で、1行に1つ {"i": 番号, "reading": "読み"} という JSON だけを出力してください。説明・前置き・コードブロックは書かないでください。"""


def has_kanji(s):
    return any("一" <= c <= "鿿" or c in "々〆" for c in s)


def ask(model, prompt, workdir):
    p = subprocess.run([CLI, "run", "--standalone", "-m", model, "--format", "json", prompt], cwd=workdir,
                       capture_output=True, text=True, timeout=600)
    texts = []
    for line in p.stdout.splitlines():
        try:
            ev = json.loads(line)
        except json.JSONDecodeError:
            continue
        if ev.get("type") == "text":
            texts.append(ev["part"].get("text", ""))
    return "".join(texts)


def parse(answer, n):
    out = {}
    for m in re.finditer(r"\{[^{}]*\}", answer):
        try:
            d = json.loads(m.group(0))
        except json.JSONDecodeError:
            continue
        if isinstance(d.get("i"), int) and isinstance(d.get("reading"), str):
            out[d["i"]] = d["reading"]
    return out


def run_chunk(mode, model, recs, workdir):
    lines = []
    for i, r in enumerate(recs):
        item = {"i": i, "text": r["text"]}
        if r.get("left"):
            item["left"] = r["left"]
        if r.get("ruby"):
            item["ruby"] = [x[:3] for x in r["ruby"]]
        if mode == "fix":
            item["reading"] = r["reading"]
        lines.append(json.dumps(item, ensure_ascii=False))
    prompt = RULES + ("\n" + FIX_NOTE if mode == "fix" else "") + "\n" + OUTPUT + "\n\n" + "\n".join(lines)
    result = {}
    todo = list(range(len(recs)))
    for _ in range(3):
        if not todo:
            break
        try:
            got = parse(ask(model, prompt, workdir), len(recs))
        except subprocess.TimeoutExpired:
            got = {}
        for i in list(todo):
            r = got.get(i)
            if r and not has_kanji(r):
                result[i] = r
                todo.remove(i)
    out = []
    for i, rec in enumerate(recs):
        if i in result:
            out.append({"id": rec["id"], "reading": result[i]})
        elif mode == "fix":
            out.append({"id": rec["id"], "reading": rec["reading"], "kept": True})
    return out, len(todo)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("mode", choices=["blind", "fix"])
    p.add_argument("input")
    p.add_argument("output")
    p.add_argument("--model", default="opencode-go/deepseek-v4.1-flash")
    p.add_argument("--chunk", type=int, default=25)
    p.add_argument("--jobs", type=int, default=8)
    a = p.parse_args()
    recs = [json.loads(l) for l in open(a.input, encoding="utf-8")]
    chunks = [recs[i:i + a.chunk] for i in range(0, len(recs), a.chunk)]
    workdir = tempfile.mkdtemp(prefix="llm-reading-")  # 空のフォルダで動かす（ファイルを触らせない）
    results = [None] * len(chunks)
    failed = 0
    with concurrent.futures.ThreadPoolExecutor(a.jobs) as ex:
        futs = {ex.submit(run_chunk, a.mode, a.model, c, workdir): k for k, c in enumerate(chunks)}
        for done, f in enumerate(concurrent.futures.as_completed(futs), 1):
            k = futs[f]
            results[k], bad = f.result()
            failed += bad
            print(f"chunk {done}/{len(chunks)} failed_sentences={failed}", file=sys.stderr, flush=True)
    with open(a.output, "w", encoding="utf-8") as f:
        for r in results:
            for x in r:
                f.write(json.dumps(x, ensure_ascii=False) + "\n")
    print(f"wrote {sum(len(r) for r in results)} / {len(recs)}  failed {failed}")


if __name__ == "__main__":
    sys.exit(main())
