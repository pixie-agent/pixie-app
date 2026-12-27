#!/bin/bash

# Pixie 内置引擎问题诊断脚本
# 用于快速检查内置引擎在 macOS x86 上的异常问题

set -e

echo "========================================"
echo "Pixie 内置引擎诊断工具"
echo "========================================"
echo ""

# 检测操作系统
OS=$(uname -s)
ARCH=$(uname -m)
echo "检测到平台: $OS $ARCH"
echo ""

# 确定日志路径
if [[ "$OS" == "Darwin" ]]; then
    LOG_DIR="$HOME/Library/Application Support/com.pixie.desktop"
    LOG_FILE="$LOG_DIR/pixie.log"
elif [[ "$OS" == "Linux" ]]; then
    LOG_DIR="$HOME/.config/pixie"
    LOG_FILE="$LOG_DIR/pixie.log"
else
    LOG_DIR="$APPDATA\\pixie"
    LOG_FILE="$LOG_DIR\\pixie.log"
fi

echo "日志文件位置: $LOG_FILE"
echo ""

# 检查日志文件是否存在
if [[ ! -f "$LOG_FILE" ]]; then
    echo "❌ 日志文件不存在！"
    echo "   可能原因："
    echo "   1. Pixie 还没有运行过"
    echo "   2. 日志写入权限问题"
    echo "   3. 应用数据目录位置异常"
    echo ""
    echo "正在检查日志目录..."
    if [[ -d "$LOG_DIR" ]]; then
        echo "✅ 日志目录存在: $LOG_DIR"
        echo "   目录内容："
        ls -la "$LOG_DIR"
    else
        echo "❌ 日志目录不存在: $LOG_DIR"
    fi
    exit 1
fi

echo "✅ 日志文件存在"
echo "   文件大小: $(du -h "$LOG_FILE" | cut -f1)"
echo "   最后修改: $(stat -f "%Sm" "$LOG_FILE" 2>/dev/null || stat -c "%y" "$LOG_FILE")"
echo ""

# 统计日志行数
TOTAL_LINES=$(wc -l < "$LOG_FILE")
echo "日志总行数: $TOTAL_LINES"
echo ""

echo "========================================"
echo "🔍 诊断结果"
echo "========================================"
echo ""

# 1. 检查启动日志
echo "1️⃣  启动日志（最后20行）"
echo "-------------------------------------------"
tail -20 "$LOG_FILE"
echo ""

# 2. 检查内置引擎相关日志
echo "2️⃣  内置引擎日志"
echo "-------------------------------------------"
if grep -q "\[builtin\]" "$LOG_FILE"; then
    echo "✅ 找到内置引擎日志"
    echo ""
    echo "最近 20 条 [builtin] 日志："
    grep "\[builtin\]" "$LOG_FILE" | tail -20
else
    echo "⚠️  没有找到内置引擎相关日志"
    echo "   可能内置引擎还没有被使用过"
fi
echo ""

# 3. 检查错误日志
echo "3️⃣  错误日志"
echo "-------------------------------------------"
if grep -qi "error" "$LOG_FILE"; then
    echo "❌ 发现错误日志："
    echo ""
    grep -i "error" "$LOG_FILE" | tail -10
else
    echo "✅ 没有发现错误日志"
fi
echo ""

# 4. 检查模型钥匙（网关钥匙 / 自定义模型的 API Key）
echo "4️⃣  模型钥匙"
echo "-------------------------------------------"
if grep -q "\[gateway\]" "$LOG_FILE"; then
    echo "最近 10 条模型网关日志（钥匙只以掩码出现）："
    grep "\[gateway\]" "$LOG_FILE" | tail -10
else
    echo "ℹ️  没有找到模型网关日志（可能已经有钥匙，或者还没领过）"
fi
echo ""
if grep -q "API key" "$LOG_FILE"; then
    echo "最近 10 条 API Key 相关日志："
    grep "API key" "$LOG_FILE" | tail -10
else
    echo "✅ 没有 API Key 相关的问题日志"
fi
echo ""

# 5. 检查网络/连接问题
echo "5️⃣  网络/连接问题"
echo "-------------------------------------------"
if grep -qi "connection\|tls\|certificate\|network" "$LOG_FILE"; then
    echo "❌ 发现网络相关错误："
    echo ""
    grep -i "connection\|tls\|certificate\|network" "$LOG_FILE" | tail -10
else
    echo "✅ 没有发现明显的网络问题"
fi
echo ""

# 6. 检查平台信息
echo "6️⃣  平台信息"
echo "-------------------------------------------"
if grep -qi "platform\|arch\|target" "$LOG_FILE"; then
    echo "平台相关日志："
    grep -i "platform\|arch\|target" "$LOG_FILE" | tail -5
else
    echo "⚠️  没有找到平台信息日志"
    echo "   建议添加平台检测日志"
fi
echo ""

# 7. 环境变量检查
echo "7️⃣  环境变量"
echo "-------------------------------------------"
if [[ -n "$ANTHROPIC_API_KEY" ]]; then
    echo "ℹ️  ANTHROPIC_API_KEY 已设置（已隐藏）：使用自己的模型"
    echo "   长度: ${#ANTHROPIC_API_KEY} 字符"
else
    echo "ℹ️  ANTHROPIC_API_KEY 未设置（默认不需要：模型钥匙由模型网关自动领取）"
fi
echo ""

# 8. 网络连接测试
echo "8️⃣  网络连接测试"
echo "-------------------------------------------"
# 默认走模型网关；设置了自己的模型时才直连 Anthropic API（或自定义的接口地址）
if [[ -n "$ANTHROPIC_API_KEY" ]]; then
    MODEL_ENDPOINT="${ANTHROPIC_BASE_URL:-https://api.anthropic.com}"
else
    MODEL_ENDPOINT="https://gateway.1forgen.site"
fi
echo "测试连接到模型接口（不带钥匙）: $MODEL_ENDPOINT"
if command -v curl &> /dev/null; then
    # 只要对方回了 HTTP 状态码（哪怕是不带钥匙时的 401 / 403）就说明连得上；000 是没连上
    HTTP_CODE=$(curl -s -o /dev/null -w "%{http_code}" --connect-timeout 5 "$MODEL_ENDPOINT" 2>/dev/null || true)
    if [[ -n "$HTTP_CODE" && "$HTTP_CODE" != "000" ]]; then
        echo "✅ 可以连接到模型接口（HTTP $HTTP_CODE）"
    else
        echo "❌ 无法连接到模型接口"
        echo "   可能的原因："
        echo "   1. 网络连接问题"
        echo "   2. 防火墙阻止"
        echo "   3. 代理设置问题"
    fi
else
    echo "⚠️  curl 命令不可用，跳过网络测试"
fi
echo ""

# 9. Rust 工具链检查
echo "9️⃣  Rust 工具链"
echo "-------------------------------------------"
if command -v rustc &> /dev/null; then
    echo "✅ Rust 已安装"
    rustc --version
    echo ""
    if command -v rustup &> /dev/null; then
        echo "已安装的编译目标："
        rustup target list | grep installed
    fi
else
    echo "⚠️  Rust 未安装"
fi
echo ""

echo "========================================"
echo "📋 诊断建议"
echo "========================================"
echo ""

# 根据诊断结果给出建议
ISSUES_FOUND=0

if grep -q "no API key" "$LOG_FILE"; then
    echo "❌ 问题：没有可用的模型钥匙（既没有自定义模型，也没有领到网关钥匙）"
    echo "   解决方案："
    echo "   1. 第一次打开应用需要联网，会自动向模型网关领钥匙；看日志里 [gateway] 开头的行"
    echo "   2. 稍后在应用里点「领取钥匙 / 重试」"
    echo "   3. 想用自己的模型：在「设置 → AI 服务 → 自定义模型」里填写"
    echo "      或 export ANTHROPIC_API_KEY=\"sk-ant-xxx\""
    echo ""
    ISSUES_FOUND=1
fi

if grep -qi "connection\|tls\|certificate" "$LOG_FILE"; then
    echo "❌ 问题：发现网络/连接错误"
    echo "   解决方案："
    echo "   1. 检查网络连接"
    echo "   2. 检查代理设置"
    echo "   3. 检查系统证书"
    echo ""
    ISSUES_FOUND=1
fi

if [[ "$ARCH" == "x86_64" ]] && [[ "$OS" == "Darwin" ]]; then
    echo "ℹ️  检测到 macOS x86_64 平台"
    echo "   这是报告有问题的平台，请关注日志中的错误"
    echo ""
fi

if [[ $ISSUES_FOUND -eq 0 ]]; then
    echo "✅ 没有发现明显问题"
    echo ""
    echo "如果问题仍然存在，请："
    echo "1. 查看完整的日志文件: cat \"$LOG_FILE\""
    echo "2. 启用 Debug 日志级别"
    echo "3. 联系开发者并提供完整的日志内容"
else
    echo "⚠️  发现了 $ISSUES_FOUND 个可能的问题"
    echo ""
    echo "请按照上述建议解决问题后重新测试"
fi

echo ""
echo "========================================"
echo "🔧 实时日志监控"
echo "========================================"
echo ""
echo "使用以下命令实时监控日志："
echo "tail -f \"$LOG_FILE\""
echo ""

echo "使用以下命令过滤内置引擎日志："
echo "tail -f \"$LOG_FILE\" | grep '\[builtin\]'"
echo ""

echo "完整日志文件："
echo "cat \"$LOG_FILE\""
