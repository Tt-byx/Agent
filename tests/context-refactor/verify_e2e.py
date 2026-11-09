"""
上下文改造的端到端验证（探针 10088，已关限流）。

设计原则：**优先用「只能靠历史才能答对」的用例**。
问「灵山大佛多高」再去问「它用多少铜」，即使历史没传对，模型也可能靠知识库猜对 ——
那种用例证明不了改造有效。所以核心用例是「我喜欢的颜色」，知识库里根本没有这个信息。
"""
import json
import re
import sys
import time
import uuid

import requests

BASE = "http://localhost:10088"
S = requests.Session()
S.trust_env = False          # 绕开系统代理，否则 localhost 会被代理拦

PASS, FAIL = "PASS", "FAIL"
results = []


# ── 基础调用 ────────────────────────────────────────────────

def guest():
    r = S.post(f"{BASE}/api/auth/guest", timeout=15)
    return r.json()["data"]["visitorToken"]


def chat(msg, token, sid=None, timeout=180):
    """同步对话，返回 (http, biz, reply, 耗时)"""
    payload = {"message": msg, "visitorToken": token}
    if sid:
        payload["sessionId"] = sid
    t = time.perf_counter()
    r = S.post(f"{BASE}/api/chat", json=payload, timeout=timeout)
    cost = time.perf_counter() - t
    try:
        d = r.json()
    except Exception:
        return r.status_code, None, r.text[:200], cost
    reply = (d.get("data") or {}).get("reply") or d.get("message") or ""
    return r.status_code, d.get("code"), reply, cost


def stream_chat(msg, token, sid=None, timeout=180):
    """流式对话，用 done 事件的 data 作为最终答案"""
    payload = {"message": msg, "visitorToken": token}
    if sid:
        payload["sessionId"] = sid
    t = time.perf_counter()
    answer, events, event = "", [], None
    with S.post(f"{BASE}/api/chat/stream", json=payload, stream=True, timeout=timeout) as r:
        if r.status_code != 200:
            body = r.text[:200]
            return r.status_code, None, body, time.perf_counter() - t, []
        for raw in r.iter_lines(decode_unicode=True):
            if raw is None:
                continue
            line = raw.strip()
            if line.startswith("event:"):
                event = line[6:].strip()
            elif line.startswith("data:"):
                data = line[5:].strip()
                events.append((event, data))
                if event == "done" and data:
                    answer = data
    return r.status_code, 200, answer, time.perf_counter() - t, events


# ── 断言工具 ────────────────────────────────────────────────

def record(name, ok, detail):
    results.append((name, PASS if ok else FAIL, detail))
    print(f"  [{'✓' if ok else '✗'}] {name}\n      {detail}")


def has(text, *candidates):
    """宽松匹配：任一候选出现即算命中"""
    return any(c in text for c in candidates)


# ── 用例 ────────────────────────────────────────────────────

def case_context_memory():
    """核心：知识库里没有的信息，只能靠历史回答"""
    print("\n=== 用例 0：纯上下文记忆（同步）===")
    tk, sid = guest(), uuid.uuid4().hex[:16]

    h1, c1, r1, t1 = chat("记住一件事：我最喜欢的颜色是蓝色", tk, sid)
    print(f"  第1轮 [{h1}/{c1}] {t1:.1f}s：{r1[:60]}")

    h2, c2, r2, t2 = chat("我最喜欢什么颜色？", tk, sid)
    ok = h2 == 200 and c2 == 200 and has(r2, "蓝色", "蓝")
    record("历史信息被模型看见（颜色）", ok,
           f"[{h2}/{c2}] {t2:.1f}s 答：{r2[:100]}")

    # 反向：换身份 + 换会话，不能知道（否则就是串了别人的数据）
    # 必须换 token：长期记忆按 memoryKey 共享，同一游客换会话本来就能召回偏好 ——
    # 那是设计如此，不是 bug。要验证的是「不同人不共享」。
    h3, c3, r3, t3 = chat("我最喜欢什么颜色？", guest(), uuid.uuid4().hex[:16])
    not_leak = not has(r3, "蓝色")
    record("换身份换会话不串历史（应当答不知道）", not_leak,
           f"[{h3}/{c3}] 答：{r3[:100]}")
    return sid


def case_pronoun_sync():
    """指代消解：同步路径"""
    print("\n=== 用例 1：指代消解（同步）===")
    tk, sid = guest(), uuid.uuid4().hex[:16]

    h1, c1, r1, t1 = chat("灵山大佛通高多少米？", tk, sid)
    print(f"  第1轮 [{h1}/{c1}] {t1:.1f}s：{r1[:70]}")

    h2, c2, r2, t2 = chat("它用了多少吨铜？", tk, sid)
    ok = h2 == 200 and c2 == 200 and has(r2, "725", "七百二十五")
    record("「它」解析为灵山大佛（725 吨）", ok,
           f"[{h2}/{c2}] {t2:.1f}s 答：{r2[:120]}")


def case_pronoun_stream():
    """指代消解：流式路径（与同步必须一致）"""
    print("\n=== 用例 2：指代消解（流式）===")
    tk, sid = guest(), uuid.uuid4().hex[:16]

    h1, c1, r1, t1, ev1 = stream_chat("灵山梵宫是哪一年建成的？", tk, sid)
    print(f"  第1轮 [{h1}/{c1}] {t1:.1f}s 事件 {len(ev1)} 个：{r1[:70]}")

    h2, c2, r2, t2, ev2 = stream_chat("它的建筑面积有多大？", tk, sid)
    ok = h2 == 200 and has(r2, "7万", "七万", "平方米", "万平方")
    record("流式路径同样能解析「它」（梵宫面积）", ok,
           f"[{h2}/{c2}] {t2:.1f}s 答：{r2[:120]}")


def case_entity_switch():
    """实体切换：连续换指代对象"""
    print("\n=== 用例 3：实体切换（大佛 → 九龙灌浴）===")
    tk, sid = guest(), uuid.uuid4().hex[:16]

    chat("灵山大佛用了多少铜？", tk, sid)
    h2, c2, r2, t2 = chat("那九龙灌浴呢？", tk, sid)
    print(f"  九龙灌浴 [{h2}/{c2}]：{r2[:70]}")

    h3, c3, r3, t3 = chat("它每天几点表演？", tk, sid)
    ok = h3 == 200 and c3 == 200 and has(r3, "点", "场", "上午", "下午", "时间")
    record("「它」切换到九龙灌浴（表演时间）", ok,
           f"[{h3}/{c3}] {t3:.1f}s 答：{r3[:120]}")


def case_anonymous():
    """匿名路径：没有 visitorToken，长期记忆关闭但短期记忆仍要工作"""
    print("\n=== 用例 4：匿名（无 visitorToken）===")
    sid = uuid.uuid4().hex[:16]
    payload = {"message": "记住：我在测试匿名路径，代号是青苹果", "sessionId": sid}

    r1 = S.post(f"{BASE}/api/chat", json=payload, timeout=180)
    d1 = r1.json()
    print(f"  第1轮 [{r1.status_code}/{d1.get('code')}]："
          f"{((d1.get('data') or {}).get('reply') or '')[:60]}")

    payload["message"] = "我刚才说的代号是什么？"
    r2 = S.post(f"{BASE}/api/chat", json=payload, timeout=180)
    d2 = r2.json()
    reply = (d2.get("data") or {}).get("reply") or ""
    ok = r2.status_code == 200 and d2.get("code") == 200 and has(reply, "青苹果")
    record("匿名也能靠短期记忆答对（青苹果）", ok,
           f"[{r2.status_code}/{d2.get('code')}] 答：{reply[:100]}")


def case_bad_input():
    """异常输入：应当 4xx，不能 500"""
    print("\n=== 用例 5：异常输入 ===")
    tk = guest()

    checks = [
        ("空消息", {"message": "", "visitorToken": tk}),
        ("超长消息", {"message": "灵" * 2500, "visitorToken": tk}),
        ("非法 sessionId", {"message": "你好", "visitorToken": tk, "sessionId": "非法 字符!"}),
    ]
    for name, payload in checks:
        r = S.post(f"{BASE}/api/chat", json=payload, timeout=60)
        try:
            code = r.json().get("code")
        except Exception:
            code = None
        ok = r.status_code < 500
        record(f"{name} 不返回 5xx", ok, f"HTTP {r.status_code}, biz={code}")


def main():
    stage = sys.argv[1] if len(sys.argv) > 1 else "core"

    if stage == "core":
        case_context_memory()
        case_pronoun_sync()
        case_pronoun_stream()
        case_entity_switch()
        case_anonymous()
        case_bad_input()

        print("\n" + "=" * 64)
        total = len(results)
        passed = sum(1 for _, s, _ in results if s == PASS)
        print(f"  合计 {passed}/{total} 通过")
        for name, status, detail in results:
            if status == FAIL:
                print(f"    失败：{name}")
        print("=" * 64)
        return 0 if passed == total else 1

    print(f"未知阶段：{stage}")
    return 2


if __name__ == "__main__":
    sys.exit(main())
