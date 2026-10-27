#!/usr/bin/env bash
# =============================================================================
# 故障演练 — 停掉一个依赖，验证主链路降级与恢复；只 stop/start，不 down，不碰数据。
#
# 用法：scripts/fault-drill.sh --yes [--skip-es] [--skip-redis] [--skip-rabbitmq]
# 前置：scripts/dev-up.sh 已拉起后端，easyorange-es / -redis / -rabbitmq 在运行。
# 判据：每个场景打印观察到的 HTTP 状态；全通过退出 0，任一失败退出 1。
# 恢复：trap 保证异常退出时把停过的容器重新拉起（数据在 volume 里）。
#
# 为什么不是「把容器都停掉看报错」：演练要证明的是「依赖坏了，主链路仍然可用」，
# 所以探针选不依赖该组件的端点——ES 停掉搜商品走 MySQL LIKE，Redis/RabbitMQ 停掉
# 商品列表照常返回 200。LLM 供应商故障由单测覆盖（ChatAppServiceTest /
# ModelCallerResilienceTest），不在本脚本里打真实模型调用。
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BASE_URL="${BASE_URL:-http://localhost:8080}"
PRODUCT_URL="$BASE_URL/api/products?pageNum=1&pageSize=1"
SEARCH_URL="$BASE_URL/api/products/search?keyword=iPhone&pageNum=1&pageSize=5"

CONFIRM=0
RUN_ES=1
RUN_REDIS=1
RUN_RABBIT=1

usage() {
    cat <<'EOF'
用法：scripts/fault-drill.sh --yes [--skip-es] [--skip-redis] [--skip-rabbitmq]
  --yes          必须显式确认（会短暂停掉本地容器，随后自动拉起）
  --skip-es      跳过 Elasticsearch 场景
  --skip-redis   跳过 Redis 场景
  --skip-rabbitmq 跳过 RabbitMQ 场景
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --yes) CONFIRM=1 ;;
        --skip-es) RUN_ES=0 ;;
        --skip-redis) RUN_REDIS=0 ;;
        --skip-rabbitmq) RUN_RABBIT=0 ;;
        -h | --help)
            usage
            exit 0
            ;;
        *)
            echo "未知参数：$1" >&2
            usage >&2
            exit 64
            ;;
    esac
    shift
done

if [ "$CONFIRM" != "1" ]; then
    usage >&2
    exit 64
fi

TOUCHED=()
PASS=0
FAIL=0

cleanup() {
    local name
    for name in "${TOUCHED[@]}"; do
        docker start "$name" >/dev/null 2>&1 || true
    done
}
trap cleanup EXIT

http_code() {
    local code
    code="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 60 "$@" 2>/dev/null)" || code=000
    printf '%s' "$code"
}

container_running() {
    [ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = "true" ]
}

wait_healthy() {
    local name="$1"
    for _ in $(seq 1 180); do
        [ "$(docker inspect -f '{{.State.Health.Status}}' "$name" 2>/dev/null)" = "healthy" ] && return 0
        sleep 1
    done
    return 1
}

wait_http() {
    local url="$1" expected="$2"
    for _ in $(seq 1 60); do
        [ "$(http_code "$url")" = "$expected" ] && return 0
        sleep 1
    done
    return 1
}

expect_http() {
    local name="$1" url="$2" expected="$3"
    local actual
    actual="$(http_code "$url")"
    if [ "$actual" = "$expected" ]; then
        echo "  PASS  $name -> HTTP $actual（期望 $expected）"
        PASS=$((PASS + 1))
        return 0
    fi
    echo "  FAIL  $name -> HTTP $actual（期望 $expected）" >&2
    FAIL=$((FAIL + 1))
    return 1
}

stop_and_touch() {
    local name="$1"
    TOUCHED+=("$name")
    docker stop "$name" --time 30 >/dev/null
}

restart_and_wait() {
    local name="$1"
    docker start "$name" >/dev/null
    if ! wait_healthy "$name"; then
        echo "  FAIL  $name 重启后未恢复 healthy" >&2
        FAIL=$((FAIL + 1))
        return 1
    fi
    echo "  PASS  $name 已恢复 healthy"
    PASS=$((PASS + 1))
}

# ── 前置：后端必须活着，否则演练没有观察对象 ──────────────────────────────
if [ "$(http_code "$PRODUCT_URL")" != "200" ]; then
    echo "后端不可用（$PRODUCT_URL 非 200）。先跑 scripts/dev-up.sh，再执行本脚本。" >&2
    exit 1
fi

echo "故障演练开始（BASE_URL=$BASE_URL）"
echo

# ── ES 停掉：检索降级到 MySQL LIKE，搜索端点仍应 200 ─────────────────────
if [ "$RUN_ES" = "1" ]; then
    if container_running easyorange-es; then
        echo "▶ 场景 1：停 Elasticsearch"
        stop_and_touch easyorange-es
        expect_http "ES 停止后搜索走 LIKE 降级" "$SEARCH_URL" 200 || true
        restart_and_wait easyorange-es || true
        if wait_http "$SEARCH_URL" 200; then
            echo "  PASS  ES 恢复后搜索回到正常路径"
            PASS=$((PASS + 1))
        else
            echo "  FAIL  ES 恢复后搜索仍不可用" >&2
            FAIL=$((FAIL + 1))
        fi
    else
        echo "▶ 跳过 ES 场景（easyorange-es 未运行）"
    fi
    echo
fi

# ── Redis 停掉：限流 / 缓存 / 预算存储 fail-open，商品列表仍应 200 ───────
if [ "$RUN_REDIS" = "1" ]; then
    if container_running easyorange-redis; then
        echo "▶ 场景 2：停 Redis"
        stop_and_touch easyorange-redis
        expect_http "Redis 停止后商品列表 fail-open" "$PRODUCT_URL" 200 || true
        restart_and_wait easyorange-redis || true
        if wait_http "$PRODUCT_URL" 200; then
            echo "  PASS  Redis 恢复后商品列表正常"
            PASS=$((PASS + 1))
        else
            echo "  FAIL  Redis 恢复后商品列表仍不可用" >&2
            FAIL=$((FAIL + 1))
        fi
    else
        echo "▶ 跳过 Redis 场景（easyorange-redis 未运行）"
    fi
    echo
fi

# ── RabbitMQ 停掉：应用可继续服务只读请求，MQ 故障不拖垮主链路 ───────────
if [ "$RUN_RABBIT" = "1" ]; then
    if container_running easyorange-rabbitmq; then
        echo "▶ 场景 3：停 RabbitMQ"
        stop_and_touch easyorange-rabbitmq
        expect_http "RabbitMQ 停止后商品列表仍可用" "$PRODUCT_URL" 200 || true
        restart_and_wait easyorange-rabbitmq || true
        if wait_http "$PRODUCT_URL" 200; then
            echo "  PASS  RabbitMQ 恢复后商品列表正常"
            PASS=$((PASS + 1))
        else
            echo "  FAIL  RabbitMQ 恢复后商品列表仍不可用" >&2
            FAIL=$((FAIL + 1))
        fi
    else
        echo "▶ 跳过 RabbitMQ 场景（easyorange-rabbitmq 未运行）"
    fi
    echo
fi

echo "──────────────────────────────────────────────"
echo "结果：PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ]
