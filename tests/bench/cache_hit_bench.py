# 语义缓存分层端到端实测（2026-11-17）
#
# 目的：给「L1 精确 / L2 语义（冷 LRU）/ L2 语义（热 LRU）」三条命中路径拿到真实延迟，
# 替换 README 里没有实测依据的「优化后 58ms」（原压测报告只写了预估 60~80ms）。
#
# 两种模式：
#   --mode organic  缓存由真实对话写入（需要 LLM API 余额充足），MISS 阶段一并实测
#   --mode seed     缓存条目预置（答案=评测集标准事实，向量=SiliconFlow bge-m3 真实计算），
#                   命中路径仍是完整端到端：HTTP→鉴权→限流→会话落库→L1/L2→实体校验→响应。
#                   命中路径本来就不调 LLM，预置不影响命中延迟的有效性。
#                   （2026-11-17 实测时 DeepSeek 余额耗尽，故用 seed 模式；
#                     MISS 参考值：当日冒烟 4561ms + 11-04 报告 P50 6224ms）
#
# 口径：
#   - 每请求独立游客凭证 + 不带 sessionId（新建会话）→ 满足条件 A（首轮）/ B（无偏好注入）
#   - 不带 requestId → 不触发幂等复用
#   - 问题取自 eval-dataset.tsv 知识/价格类（可缓存工具白名单），避开寒暄/天气/演出快路径
#   - 每阶段用 scenic_cache_layer_total 增量验证命中层；变体预计算余弦相似度 >= 0.955，
#     且要求「变体与全部基础问题的相似度 argmax 必须是自己的基础问题」（防跨题误命中）
#
# 运行：python cache_hit_bench.py [--base http://localhost:10086] [--mode seed|organic]
# 产出：cache-hit-result-<date>.json + 控制台摘要

import argparse
import hashlib
import json
import math
import re
import statistics
import subprocess
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import date
from pathlib import Path

import requests

sys.stdout.reconfigure(encoding="utf-8")

ROOT = Path(__file__).resolve().parents[2]
ENV_FILE = ROOT / ".env"
MIN_SIM = 0.955
REPEAT = 3
CONCURRENCY = 10
CONCURRENT_REQUESTS = 30

# 基础问题 → (语义变体, 预置答案, TTL 档)。变体取自 eval-dataset.tsv 或最小改写，实体词不变。
GROUPS = [
    ("灵山大佛通高多少米", ["灵山大佛通高有多高", "灵山大佛通高高度是多少"],
     "灵山大佛通高88米，其中佛体本身79米，底下的莲花瓣高9米；如果把台基也算上，总高达到101.5米。", "FACT"),
    ("灵山大佛用了多少吨铜", ["灵山大佛用铜量是多少吨"],
     "灵山大佛用铜量约725吨，佛体由一千多块厚6到8毫米的铜壁板拼接而成。", "FACT"),
    ("灵山大佛的铜壁板有多少块", ["灵山大佛的铜壁板数量是多少"],
     "灵山大佛的铜壁板共有1560块，每块厚6到8毫米，拼接焊缝总长度约35公里。", "FACT"),
    ("灵山大佛的焊缝总长度是多少", ["灵山大佛的焊缝总长度有多大", "灵山大佛的焊缝总长度有多少"],
     "灵山大佛的焊缝总长度约35公里，由一千多块铜壁板拼接而成。", "FACT"),
    ("灵山大佛的登云道有多少级台阶", ["灵山大佛登云道的台阶有多少级"],
     "灵山大佛的登云道共有216级台阶，是登临大佛平台的步道。", "FACT"),
    ("灵山胜境位于哪个城市", ["灵山胜境在哪个城市"],
     "灵山胜境位于江苏省无锡市，地处太湖之滨。", "FACT"),
    ("灵山胜境是国家几A级旅游景区", ["灵山胜境是几A级景区"],
     "灵山胜境是国家5A级旅游景区。", "FACT"),
    ("灵山胜境成人门票多少钱", ["灵山胜境成人门票的票价是多少", "灵山胜境成人门票收费多少"],
     "灵山胜境成人门票210元，半价票105元，网购联票225元。", "PRICE"),
]

ANAPHORS = ["它", "他", "她", "这个", "那个", "这里", "那里", "我", "咱"]


def load_env():
    env = {}
    for line in ENV_FILE.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            k, v = line.split("=", 1)
            env[k] = v.strip()
    return env


def normalize(q: str) -> str:
    # 与服务端 CacheNormalizer 同规则
    s = q.strip()
    s = "".join(chr(ord(c) - 0xFEE0) if 0xFF01 <= ord(c) <= 0xFF5E else c for c in s)
    s = re.sub(r"\s+", " ", s).strip().rstrip("。！？.!?~～")
    return "".join(chr(ord(c) + 32) if "A" <= c <= "Z" else c for c in s)


def cosine(a, b):
    dot = sum(x * y for x, y in zip(a, b))
    return dot / (math.sqrt(sum(x * x for x in a)) * math.sqrt(sum(x * x for x in b)))


def embed_all(env, texts):
    r = requests.post(
        env["SCENIC_EMBEDDING_BASE_URL"].rstrip("/") + "/embeddings",
        headers={"Authorization": "Bearer " + env["SCENIC_EMBEDDING_API_KEY"]},
        json={"model": env.get("SCENIC_EMBEDDING_MODEL", "BAAI/bge-m3"), "input": texts},
        timeout=60,
    )
    r.raise_for_status()
    return [d["embedding"] for d in sorted(r.json()["data"], key=lambda d: d["index"])]


def docker_exec(container, *cmd):
    r = subprocess.run(["docker", "exec", container, *cmd],
                       capture_output=True, text=True, encoding="utf-8", errors="replace")
    if r.returncode != 0:
        raise RuntimeError(f"docker exec {container} 失败: {(r.stderr or '').strip()[:200]}")
    return (r.stdout or "").strip()


def psql(sql):
    return docker_exec("pgvector", "psql", "-U", "postgres", "-d", "scenic_vectors", "-t", "-A", "-c", sql)


def clear_cache():
    psql("TRUNCATE semantic_cache;")
    deleted = docker_exec("scenic-redis", "redis-cli", "eval",
                          "local ks=redis.call('keys','cache:*') "
                          "for i=1,#ks do redis.call('del',ks[i]) end return #ks", "0")
    print(f"[setup] semantic_cache 已清空，Redis cache:* 删除 {deleted} 个键")


def current_index_version():
    out = psql("select metadata->>'index_version' from semantic_cache limit 1;")
    if out:
        return int(out)
    # 表空时从 app 日志拿（RagIndexVersion 启动时打印）
    log = (ROOT / "backend-java" / "host-app.log")
    if log.exists():
        m = re.findall(r"知识库索引版本：(\d+)", log.read_text(encoding="utf-8", errors="replace"))
        if m:
            return int(m[-1])
    raise RuntimeError("无法确定当前索引版本")


def seed_cache(env, version, bases_vecs, organic_answers):
    now_ms = int(time.time() * 1000)
    emb_tag = env.get("SCENIC_EMBEDDING_MODEL", "BAAI/bge-m3") + "@1024"
    for (base, variants, answer, ttl_class), vec in zip(GROUPS, bases_vecs):
        answer = organic_answers.get(base, answer)
        meta = {"query": base, "cached_at": str(now_ms), "scope": "public",
                "index_version": str(version), "ttl_class": ttl_class,
                "embedding_model": emb_tag}
        vec_lit = "[" + ",".join(repr(x) for x in vec) + "]"
        sql = (f"INSERT INTO semantic_cache (embedding_id, embedding, text, metadata) "
               f"VALUES ('{uuid.uuid4()}', '{vec_lit}'::vector, '{answer}', '{json.dumps(meta, ensure_ascii=False)}'::json);")
        psql(sql)
        # L1：key = cache:exact:sha256(normalized|public|version)，值 = CachedAnswer JSON
        key = "cache:exact:" + hashlib.sha256(
            (normalize(base) + "|public|" + str(version)).encode("utf-8")).hexdigest()
        payload = json.dumps({"answer": answer, "query": base, "ttlClass": ttl_class,
                              "cachedAt": now_ms, "score": 1.0}, ensure_ascii=False)
        docker_exec("scenic-redis", "redis-cli", "SET", key, payload, "EX", "86400")
    n = psql("select count(*) from semantic_cache;")
    print(f"[seed] 已预置 {n} 条 L2 + 对应 L1（索引版本 {version}，向量=bge-m3 真实计算，"
          f"答案=评测集标准事实{'，其中含真实 LLM 回答 ' + str(len(organic_answers)) + ' 条' if organic_answers else ''}）")


class Bench:
    def __init__(self, base):
        self.base = base.rstrip("/")
        self.session = requests.Session()

    def guest(self):
        r = self.session.post(self.base + "/api/auth/guest", timeout=10)
        r.raise_for_status()
        return r.json()["data"]["visitorToken"]

    def chat(self, message):
        tok = self.guest()
        t0 = time.perf_counter()
        r = self.session.post(self.base + "/api/chat",
                              json={"message": message, "visitorToken": tok}, timeout=150)
        dt = (time.perf_counter() - t0) * 1000
        body = r.json() if r.status_code == 200 else {}
        return {"ms": round(dt, 1), "status": r.status_code,
                "reply": (body.get("data") or {}).get("reply")}

    def metrics(self):
        text = self.session.get(self.base + "/actuator/prometheus", timeout=10).text
        out = {}
        for line in text.splitlines():
            m = re.match(r'^(scenic_cache[\w.]*)(\{[^}]*\})?\s+([\d.eE+-]+)$', line)
            if m:
                name, labels, val = m.groups()
                out[name + (labels or "")] = float(val)
        return out

    @staticmethod
    def delta(before, after, key):
        return after.get(key, 0.0) - before.get(key, 0.0)


def stats(samples):
    if not samples:
        return {}
    s = sorted(samples)
    def pct(p):
        return round(s[min(len(s) - 1, int(math.ceil(p / 100 * len(s))) - 1)], 1)
    return {"n": len(s), "mean": round(statistics.mean(s), 1), "p50": pct(50),
            "p90": pct(90), "p99": pct(99), "max": round(s[-1], 1)}


def run_phase(bench, name, items, expect_layer):
    before = bench.metrics()
    records = []
    for msg, exp in items:
        rec = bench.chat(msg)
        rec["message"] = msg
        rec["verified"] = (rec["status"] == 200 and rec["reply"] is not None
                           and "暂时不可用" not in rec["reply"]
                           and (exp is None or rec["reply"] == exp))
        if not rec["verified"]:
            print(f"  [fail] {msg} → status={rec['status']} reply={str(rec['reply'])[:60]}")
        records.append(rec)
    after = bench.metrics()
    hit_delta = bench.delta(before, after, f'scenic_cache_layer_total{{layer="{expect_layer}",result="hit"}}')
    miss_delta = bench.delta(before, after, f'scenic_cache_layer_total{{layer="{expect_layer}",result="miss"}}')
    lsum = bench.delta(before, after, f'scenic_cache_hit_duration_seconds_sum{{layer="{expect_layer}"}}')
    lcnt = bench.delta(before, after, f'scenic_cache_hit_duration_seconds_count{{layer="{expect_layer}"}}')
    ok = [r["ms"] for r in records if r["verified"]]
    result = {"phase": name, "requests": len(records), "verified_ok": len(ok),
              "layer_hit_delta": hit_delta, "layer_miss_delta": miss_delta,
              "internal_lookup_avg_ms": round(lsum / lcnt * 1000, 1) if lcnt else None,
              "latency_all": stats([r["ms"] for r in records]),
              "latency_verified": stats(ok), "records": records}
    print(f"[{name}] n={len(records)} 验证通过={len(ok)} {expect_layer}命中增量={hit_delta:.0f} "
          f"层内检索均值={result['internal_lookup_avg_ms']}ms P50={result['latency_verified'].get('p50')}ms")
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://localhost:10086")
    ap.add_argument("--mode", choices=["seed", "organic"], default="seed")
    args = ap.parse_args()
    env = load_env()
    bench = Bench(args.base)
    assert bench.session.get(args.base + "/actuator/health", timeout=10).json().get("status") == "UP"

    # 抢救表里已有的真实 LLM 回答（如果有），再清场
    organic_answers = {}
    try:
        rows = psql("select metadata->>'query', text from semantic_cache;")
        for line in rows.splitlines():
            if "\t" in line:
                q, a = line.split("\t", 1)
                organic_answers[q] = a
    except Exception:
        pass
    version = current_index_version()
    clear_cache()

    # 向量预计算：基础问题 + 全部变体
    bases = [g[0] for g in GROUPS]
    variants = [(g[0], v) for g in GROUPS for v in g[1]]
    all_texts = bases + [v for _, v in variants]
    vecs = embed_all(env, all_texts)
    bases_vecs, var_vecs = vecs[:len(bases)], vecs[len(bases):]

    pairs = []
    for (base, variant), vvec in zip(variants, var_vecs):
        sims = [cosine(vvec, bv) for bv in bases_vecs]
        best = max(range(len(sims)), key=lambda i: sims[i])
        sim = sims[best]
        ok = (bases[best] == base and sim >= MIN_SIM
              and normalize(base) != normalize(variant)
              and not any(a in variant for a in ANAPHORS))
        pairs.append({"base": base, "variant": variant, "sim": round(sim, 4),
                      "argmax_base": bases[best], "used": ok})
        print(f"[sim] {variant} ←→ {base} = {sim:.4f} {'✓' if ok else '✗'}")
    used_pairs = [p for p in pairs if p["used"]]
    if len(used_pairs) < 4:
        print("有效变体对不足 4 组，终止"); sys.exit(1)

    results = {"date": str(date.today()), "base_url": args.base, "mode": args.mode,
               "index_version": version, "min_sim": MIN_SIM, "pairs": pairs, "phases": [],
               "environment": "app 宿主机直跑（prod profile，jar=HEAD），中间件 Docker；"
                              "容器→DeepSeek TLS 在本机被掐断，故 app 走宿主机网络",
               "miss_reference": {"smoke_2026_11_17_ms": 4561, "report_2026_11_04_p50_ms": 6224}}

    try:
        if args.mode == "seed":
            seed_cache(env, version, bases_vecs, organic_answers)
            base_reply = {g[0]: organic_answers.get(g[0], g[2]) for g in GROUPS}
            cached_bases = bases
            # 预热：3 次 L1 命中不计入统计（排除 JIT/连接池冷启动影响）
            for _ in range(3):
                bench.chat(bases[0])
        else:
            miss = run_phase(bench, "MISS（完整链路）", [(b, None) for b in bases], "semantic")
            base_reply = {r["message"]: r["reply"] for r in miss["records"] if r["verified"]}
            cached = set(psql("select metadata->>'query' from semantic_cache;").splitlines())
            cached_bases = [b for b in base_reply if b in cached]
            miss["cached_bases"] = cached_bases
            results["phases"].append(miss)

        results["cached_bases"] = cached_bases
        l1_items = [(b, base_reply[b]) for b in cached_bases for _ in range(REPEAT)]
        results["phases"].append(run_phase(bench, "L1 精确命中", l1_items, "exact"))

        cold_pairs = [p for p in used_pairs if p["base"] in cached_bases]
        cold_items = [(p["variant"], base_reply[p["base"]]) for p in cold_pairs]
        cold = run_phase(bench, "L2 语义命中·冷LRU", cold_items, "semantic")
        ok_variants = {r["message"] for r in cold["records"] if r["verified"] and r["ms"] < 1500}
        results["phases"].append(cold)

        def exp_of(v):
            return base_reply[next(p["base"] for p in cold_pairs if p["variant"] == v)]
        warm_items = [(v, exp_of(v)) for v in sorted(ok_variants) for _ in range(REPEAT)]
        results["phases"].append(run_phase(bench, "L2 语义命中·热LRU", warm_items, "semantic"))

        warm_list = [(v, exp_of(v)) for v in sorted(ok_variants)]
        before = bench.metrics()
        def one(i):
            msg, exp = warm_list[i % len(warm_list)]
            rec = bench.chat(msg)
            rec["message"] = msg
            rec["verified"] = rec["status"] == 200 and rec["reply"] == exp
            return rec
        with ThreadPoolExecutor(CONCURRENCY) as pool:
            conc_records = list(pool.map(one, range(CONCURRENT_REQUESTS)))
        after = bench.metrics()
        conc_ok = [r["ms"] for r in conc_records if r["verified"]]
        conc = {"phase": f"L2 热LRU·{CONCURRENCY}并发", "requests": len(conc_records),
                "verified_ok": len(conc_ok),
                "layer_hit_delta": bench.delta(before, after, 'scenic_cache_layer_total{layer="semantic",result="hit"}'),
                "latency_all": stats([r["ms"] for r in conc_records]),
                "latency_verified": stats(conc_ok), "records": conc_records}
        print(f"[{conc['phase']}] n={len(conc_records)} 验证通过={len(conc_ok)} "
              f"P50={conc['latency_verified'].get('p50')}ms P99={conc['latency_verified'].get('p99')}ms")
        results["phases"].append(conc)
    finally:
        out = Path(__file__).parent / f"cache-hit-result-{date.today()}.json"
        out.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"\n结果已写入 {out}")

    print("\n========== 摘要（验证通过样本） ==========")
    for ph in results["phases"]:
        s = ph["latency_verified"]
        print(f"{ph['phase']:<24} n={s.get('n',0):>3}  P50={s.get('p50','-'):>8}ms  "
              f"P90={s.get('p90','-'):>8}ms  P99={s.get('p99','-'):>8}ms  mean={s.get('mean','-'):>8}ms")


if __name__ == "__main__":
    main()