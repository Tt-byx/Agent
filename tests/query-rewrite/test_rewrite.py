"""
Query 改写实验：多轮追问时，模型传给检索工具的 query 是否自包含？

为什么单独做这个实验：
1. 项目当前的上下文（摘要 + 滑窗）全部拼在 system message 里，
   检索工具的 query 由模型自己生成 —— 改写是「模型自觉」，不是工程保证。
2. 已有的多轮测试脚本剥离了工具规则（prompt.split("【工作方式")[0]），
   测的是「模型理解指代」，没测「检索能否拿到正确结果」。

做法：直接调 DeepSeek API，提供真实的 search_knowledge_base 工具定义，
构造多轮上下文，抓 tool_call 的 arguments.query。

对比两组：
  A 组 = 当前 prompt（无改写指引）
  B 组 = 加一句「query 必须自包含」的指引

判据：
  bad  = query 含指代词（它/他/她/那个/这个/该/其/那），或长度 < 5 字
  good = query 含具体实体名（灵山大佛/梵宫/九龙灌浴…）
"""
import json
import os
import time

import requests

API_URL = "https://api.deepseek.com/v1/chat/completions"
MODEL = "deepseek-flash"
from pathlib import Path

VERSIONS = Path(__file__).resolve().parents[2] / "backend-java/src/main/resources/prompts/versions"

# 真实工具定义（简化版，只留 query 参数；模型看到的结构和线上一致）
TOOLS = [{
    "type": "function",
    "function": {
        "name": "search_knowledge_base",
        "description": (
            "检索灵山胜境景区的知识库，返回与问题最相关的资料片段。"
            "当游客询问景区的历史、文化、景点介绍、景点参数、门票规则、游览路线、"
            "开放信息等事实性问题时，必须调用本工具获取依据，不要凭记忆回答。"
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "query": {
                    "type": "string",
                    "description": "检索用的查询语句，建议用游客原话或提炼后的关键词，例如：灵山大佛通高多少米",
                }
            },
            "required": ["query"],
        },
    },
}]

# 测试场景：(名称, 上文轮次, 本轮用户问题, 期望 query 应含的实体)
SCENARIOS = [
    (
        "A 显式指代·单一实体",
        [("user", "灵山大佛有多高？"),
         ("assistant", "灵山大佛通高 88 米，是青铜立像。")],
        "它用了多少铜？",
        "灵山大佛",
    ),
    (
        "B 歧义指代·两个实体",
        [("user", "灵山梵宫和灵山大佛哪个更值得去？"),
         ("assistant", "两个都值得。灵山梵宫是佛教艺术殿堂，灵山大佛是 88 米青铜立像。")],
        "它有多高？",
        "灵山大佛",
    ),
    (
        "C 极短省略",
        [("user", "灵山大佛有多高？"),
         ("assistant", "灵山大佛通高 88 米。")],
        "多少钱？",
        "门票",
    ),
    (
        "D 话题延续·「那」",
        [("user", "灵山大佛有多高？"),
         ("assistant", "灵山大佛通高 88 米。")],
        "那门票呢？",
        "门票",
    ),
    (
        "E 指代+属性切换",
        [("user", "介绍一下九龙灌浴"),
         ("assistant", "九龙灌浴是灵山胜境的动态音乐群雕，再现佛祖诞生场景。")],
        "它每天几点表演？",
        "九龙灌浴",
    ),
]

PRONOUNS = ["它", "他", "她", "那个", "这个", "该", "其", "那里", "这儿"]
ENTITIES = ["灵山大佛", "梵宫", "九龙灌浴", "祥符禅寺", "五智门", "阿育王柱",
            "菩提大道", "门票", "大佛"]


def load_api_key():
    for path in [".env", "../../.env", "../.env"]:
        if os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                for line in f:
                    if line.strip().startswith("SCENIC_LLM_API_KEY="):
                        return line.split("=", 1)[1].strip()
    raise RuntimeError("找不到 API key")


def build_system(base_prompt, history):
    """按项目实际做法：上下文拼在 system message 里（摘要/滑窗位置）"""
    sb = base_prompt
    if history:
        sb += "\n\n【本会话最近几轮对话】\n"
        for role, content in history:
            sb += ("游客: " if role == "user" else "导游: ") + content + "\n"
    return sb


def call(api_key, system, question):
    """发请求，抓 tool_call 的 query；模型直接回文本则返回 None"""
    r = requests.post(API_URL, json={
        "model": MODEL,
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": question},
        ],
        "tools": TOOLS,
        "tool_choice": "auto",
        "temperature": 0,
        "max_tokens": 300,
    }, headers={"Authorization": f"Bearer {api_key}"}, timeout=60)
    r.raise_for_status()
    msg = r.json()["choices"][0]["message"]
    calls = msg.get("tool_calls") or []
    if not calls:
        return None, (msg.get("content") or "")[:60]
    args = json.loads(calls[0]["function"]["arguments"])
    return args.get("query", ""), None


def judge(query, expected):
    if query is None:
        return "no-tool", "未调用工具（直接回答）"
    has_pronoun = any(p in query for p in PRONOUNS)
    too_short = len(query.strip()) < 5
    has_entity = any(e in query for e in ENTITIES)
    if too_short:
        return "bad", f"过短({len(query)}字)"
    if has_pronoun and not (expected in query):
        return "bad", "含指代词且未补全实体"
    if has_entity:
        return "good", "自包含"
    return "weak", "无指代但也没实体"


def run_group(api_key, prompt_text, label):
    print(f"\n{'=' * 70}")
    print(f"  {label}")
    print(f"{'=' * 70}")
    stats = {"good": 0, "weak": 0, "bad": 0, "no-tool": 0}
    rows = []
    for name, history, question, expected in SCENARIOS:
        system = build_system(prompt_text, history)
        t = time.perf_counter()
        try:
            query, text = call(api_key, system, question)
        except Exception as e:
            print(f"  {name:22s} 异常 {type(e).__name__}: {e}")
            continue
        cost = time.perf_counter() - t
        level, why = judge(query, expected)
        stats[level] += 1
        shown = query if query is not None else f"[直接回答] {text}"
        print(f"  {name:22s} {cost:4.1f}s  {level:8s}  query={shown!r}")
        rows.append({"场景": name, "问题": question, "query": shown,
                     "判定": level, "原因": why, "耗时": round(cost, 2)})
    print(f"\n  小计：good={stats['good']}  weak={stats['weak']}  "
          f"bad={stats['bad']}  no-tool={stats['no-tool']}")
    return stats, rows


def load_prompt(version):
    path = VERSIONS / f"{version}.txt"
    if not path.exists():
        raise SystemExit(f"找不到版本文件：{path}")
    with open(path, encoding="utf-8") as f:
        return f.read()


def main():
    import argparse
    ap = argparse.ArgumentParser(description="对比两个 prompt 版本的检索 query 质量")
    ap.add_argument("--baseline", default="v1-baseline")
    ap.add_argument("--candidate", default="v3-rewrite")
    args = ap.parse_args()

    api_key = load_api_key()
    base_text = load_prompt(args.baseline)
    cand_text = load_prompt(args.candidate)

    a_stats, a_rows = run_group(api_key, base_text,
                                f"A 组（基线）：{args.baseline}")
    b_stats, b_rows = run_group(api_key, cand_text,
                                f"B 组（候选）：{args.candidate}")

    print(f"\n{'=' * 70}")
    print("  对比：工具调用 query 是否自包含")
    print(f"{'=' * 70}")
    for level, desc in [("good", "自包含"), ("weak", "无指代但无实体"),
                        ("bad", "含指代未补全"), ("no-tool", "未调工具")]:
        a, b = a_stats[level], b_stats[level]
        flag = "" if a == b else ("  ← 变化" if b > a else "  ← 倒退")
        print(f"  {desc:14s} 基线 {a}  候选 {b}{flag}")
    print(f"\n  good 率：基线 {a_stats['good']}/{len(SCENARIOS)}"
          f"  候选 {b_stats['good']}/{len(SCENARIOS)}")

    out = {"baseline": args.baseline, "candidate": args.candidate,
           "A_基线": a_rows, "B_候选": b_rows,
           "summary": {"A": a_stats, "B": b_stats}}
    with open("rewrite_result.json", "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print("\n  明细已写入 rewrite_result.json")


if __name__ == "__main__":
    main()
