//! 远程办公（控制端）：配对链接解析。
//!
//! 控制端拿到的是被控端（Pixie 桌面 / p2p-screen 宿主）给出的配对地址：
//!   · 云端：`https://p2ps.1forgen.site/pair?r=<房间>&k=<配对令牌>`（或带访客凭据 `g=`）
//!   · 局域网：`http://<ip>:<端口>/pair?r=<房间>&k=<令牌>&n=<名字>`
//! 解析规则与 p2p-screen 的 view-core.js（parsePastedTarget / readPairParams）一致，
//! 以 PROTOCOL.md v2 为契约：解析出信令 WebSocket 地址、房间与凭据，前端据此拼内嵌 /view 页面地址。
//!
//! 解析放 Rust 是为了让它有单元测试可跑（本仓库没有前端测试框架）。

use serde::Serialize;

/// 房间 ID：16 个字符，小写字母 a–z 与数字 2–7（base32 风格，去掉易混字符）。
const ROOM_RE_LEN: usize = 16;
/// 配对令牌：22 个字符，URL 安全 base64 字符集。
const TOKEN_RE_LEN: usize = 22;
/// 访客凭据：16 个字符，与房间同一字符集。
const GUEST_RE_LEN: usize = 16;
/// 官方信令站点（与 p2p-screen 共用；doc §2：原样复用，不改）。
const CLOUD_HOST: &str = "p2ps.1forgen.site";

/// 解析结果：前端拿它拼 `/view.html?r=…&g|k=…&s=<signal_url>`。
#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct PairTarget {
    /// 信令 WebSocket 地址（ws:// 或 wss://…/signal）。
    pub signal_url: String,
    /// 配对地址里站点的 origin（http/https），用于展示。
    pub origin: String,
    /// 房间 ID。
    pub room: String,
    /// 配对令牌（k=）；可能为空。
    pub token: String,
    /// 访客凭据（g=）；可能为空。
    pub guest: String,
    /// 被控端显示名（n=，可选；没有就空）。
    pub host_name: String,
    /// "cloud"（官方信令站点）| "lan"（私有网段 / localhost）| "custom"（其它）。
    pub kind: String,
}

fn is_room_char(c: char) -> bool {
    matches!(c, 'a'..='z' | '2'..='7')
}

fn is_token_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || c == '-' || c == '_'
}

/// 校验房间 / 访客凭据（同一字符集与长度），返回小写形式。
fn validate_base32(value: &str, len: usize) -> Option<String> {
    let v = value.trim().to_lowercase();
    if v.len() != len || !v.chars().all(is_room_char) {
        return None;
    }
    Some(v)
}

fn validate_token(value: &str) -> Option<String> {
    let v = value.trim();
    if v.len() != TOKEN_RE_LEN || !v.chars().all(is_token_char) {
        return None;
    }
    Some(v.to_string())
}

/// 信令地址：与 view-core.js 的 SIGNAL_RE 同义 —— `ws(s)://<主机>[:<端口>]/signal`，路径必须正好是 /signal。
fn signal_from_origin(origin: &str) -> Option<String> {
    let ws = origin.replacen("http", "ws", 1);
    // origin 形如 http://host[:port]；replacen 只换第一个 "http"（https → wss，http → ws）。
    if !ws.starts_with("ws://") && !ws.starts_with("wss://") {
        return None;
    }
    Some(format!("{ws}/signal"))
}

/// 目标站点类型：官方云端 / 局域网（RFC1918、IPv6 内网、localhost）/ 其它。
fn classify_kind(host: &str) -> &'static str {
    let host = host.trim_start_matches('[').trim_end_matches(']');
    let host = host.split('%').next().unwrap_or(host); // 去掉 IPv6 zone（fe80::1%en0）
    if host.eq_ignore_ascii_case(CLOUD_HOST) {
        return "cloud";
    }
    if host.eq_ignore_ascii_case("localhost") || host == "::1" {
        return "lan";
    }
    if let Ok(ip) = host.parse::<std::net::IpAddr>() {
        return match ip {
            std::net::IpAddr::V4(v4) => {
                let o = v4.octets();
                if o[0] == 10
                    || o[0] == 127
                    || (o[0] == 192 && o[1] == 168)
                    || (o[0] == 172 && (16..=31).contains(&o[1]))
                    || (o[0] == 169 && o[1] == 254)
                {
                    "lan"
                } else {
                    "custom"
                }
            }
            std::net::IpAddr::V6(v6) => {
                let seg = v6.segments();
                if (seg[0] & 0xfe00) == 0xfc00 || (seg[0] & 0xffc0) == 0xfe80 {
                    "lan"
                } else {
                    "custom"
                }
            }
        };
    }
    "custom"
}

/// 解析粘贴进来的配对地址。返回 Err(错误码)——前端按码给三语文案。
/// 错误码与 view-core.js 的 reason 对齐：empty / bad-url / bad-scheme / no-room / bad-room /
/// legacy-key / bad-token / bad-guest / bad-signal。
pub fn parse_pair_link(input: &str) -> Result<PairTarget, String> {
    // 与 parsePastedTarget 相同的整备：全角标点转半角、缺 scheme 补 http://。
    let body = input
        .trim()
        .replace('：', ":")
        .replace('？', "?")
        .replace('＆', "&");
    if body.is_empty() {
        return Err("empty".into());
    }
    // 与 parsePastedTarget 相同：没写 scheme 就当 http://（只写了主机和端口）。
    let body = if body.contains("://") {
        body
    } else {
        format!("http://{body}")
    };

    let url = url::Url::parse(&body).map_err(|_| "bad-url".to_string())?;
    if !matches!(url.scheme(), "http" | "https" | "ws" | "wss") {
        return Err("bad-scheme".into());
    }
    // 归一化 origin（scheme + host + 非默认端口），与 JS `new URL(...).origin` 一致。
    let origin = url.origin().ascii_serialization();
    let host = url.host_str().unwrap_or("").to_string();
    let path = url.path().to_string();

    // 查询参数：r 必填，k / g 可选；旧版 key= 明确拒绝（v1 服务密钥，不能连）。
    let mut room = String::new();
    let mut token = String::new();
    let mut guest = String::new();
    let mut host_name = String::new();
    let mut has_legacy_key = false;
    for (k, v) in url.query_pairs() {
        match k.as_ref() {
            "r" => room = v.trim().to_string(),
            "k" => token = v.trim().to_string(),
            "g" => guest = v.trim().to_string(),
            "n" => {
                // 显示名：截到 64 个字符，不参与连接。
                host_name = v.chars().take(64).collect();
            }
            "key" => has_legacy_key = true,
            _ => {}
        }
    }
    if room.is_empty() {
        return Err("no-room".into());
    }
    let room = validate_base32(&room, ROOM_RE_LEN).ok_or("bad-room")?;
    if has_legacy_key && guest.is_empty() {
        return Err("legacy-key".into());
    }
    let token = if token.is_empty() {
        String::new()
    } else {
        validate_token(&token).ok_or("bad-token")?
    };
    let guest = if guest.is_empty() {
        String::new()
    } else {
        validate_base32(&guest, GUEST_RE_LEN).ok_or("bad-guest")?
    };

    // 信令地址：粘贴地址自带站点推导（同 parsePastedTarget 的 wsOrigin(url.origin)）。
    // 内嵌页面 URL 里的 s= 参数与这里一致。粘贴的就是 ws(s)://…/signal 时直接当信令地址用（方便手工调试）。
    let signal_url = if matches!(url.scheme(), "ws" | "wss") && path == "/signal" {
        format!("{origin}/signal")
    } else {
        signal_from_origin(&origin).ok_or("bad-signal")?
    };
    // 统一再校验一次形状（与 view-core.js 的 SIGNAL_RE 同义：ws(s)://…/signal）。
    if !(signal_url.starts_with("ws://") || signal_url.starts_with("wss://"))
        || !signal_url.ends_with("/signal")
    {
        return Err("bad-signal".into());
    }

    let kind = classify_kind(&host).to_string();
    Ok(PairTarget {
        signal_url,
        origin,
        room,
        token,
        guest,
        host_name,
        kind,
    })
}

/// Tauri 命令：前端粘贴配对链接后调用。
#[tauri::command]
pub fn remote_parse_pair_link(input: String) -> Result<PairTarget, String> {
    parse_pair_link(&input)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse(s: &str) -> Result<PairTarget, String> {
        parse_pair_link(s)
    }

    #[test]
    fn cloud_pair_url_with_token() {
        let t = parse("https://p2ps.1forgen.site/pair?r=abcdefgh234567ij&k=abcdefghij0123456789Ab&n=办公室电脑").unwrap();
        assert_eq!(t.signal_url, "wss://p2ps.1forgen.site/signal");
        assert_eq!(t.origin, "https://p2ps.1forgen.site");
        assert_eq!(t.room, "abcdefgh234567ij");
        assert_eq!(t.token, "abcdefghij0123456789Ab");
        assert_eq!(t.guest, "");
        assert_eq!(t.host_name, "办公室电脑");
        assert_eq!(t.kind, "cloud");
    }

    #[test]
    fn lan_pair_url_ipv4() {
        let t = parse("http://192.168.1.20:8899/pair?r=abcdefgh234567ij&k=abcdefghij0123456789_z")
            .unwrap();
        assert_eq!(t.signal_url, "ws://192.168.1.20:8899/signal");
        assert_eq!(t.kind, "lan");
        assert_eq!(t.token, "abcdefghij0123456789_z");
    }

    #[test]
    fn guest_credential_url() {
        let t =
            parse("https://p2ps.1forgen.site/pair?r=abcdefgh234567ij&g=bcdm234567npqrst").unwrap();
        assert_eq!(t.guest, "bcdm234567npqrst");
        assert_eq!(t.token, "");
    }

    #[test]
    fn missing_scheme_is_filled() {
        let t =
            parse("192.168.1.20:8899/pair?r=abcdefgh234567ij&k=abcdefghij0123456789Ab").unwrap();
        assert_eq!(t.signal_url, "ws://192.168.1.20:8899/signal");
        assert_eq!(t.kind, "lan");
    }

    #[test]
    fn full_width_punctuation_normalized() {
        let t =
            parse("https：//p2ps.1forgen.site/pair？r=abcdefgh234567ij＆k=abcdefghij0123456789Ab")
                .unwrap();
        assert_eq!(t.signal_url, "wss://p2ps.1forgen.site/signal");
    }

    #[test]
    fn localhost_is_lan() {
        let t = parse("http://localhost:8899/pair?r=abcdefgh234567ij").unwrap();
        assert_eq!(t.kind, "lan");
        assert_eq!(t.signal_url, "ws://localhost:8899/signal");
    }

    #[test]
    fn ipv6_loopback_and_lan() {
        let t = parse("http://[::1]:8899/pair?r=abcdefgh234567ij").unwrap();
        assert_eq!(t.kind, "lan");
        let t = parse("http://[fd12:3456:789a::1]:8899/pair?r=abcdefgh234567ij").unwrap();
        assert_eq!(t.kind, "lan");
    }

    #[test]
    fn public_ip_is_custom() {
        let t = parse("http://203.0.113.9:8899/pair?r=abcdefgh234567ij").unwrap();
        assert_eq!(t.kind, "custom");
    }

    #[test]
    fn rejects_empty() {
        assert_eq!(parse("   ").unwrap_err(), "empty");
    }

    #[test]
    fn rejects_bad_url_and_scheme() {
        assert_eq!(parse("not a url at all!!:").unwrap_err(), "bad-url");
        assert_eq!(
            parse("ftp://p2ps.1forgen.site/pair?r=abcdefgh234567ij").unwrap_err(),
            "bad-scheme"
        );
        assert_eq!(parse("javascript://alert(1)").unwrap_err(), "bad-scheme");
    }

    #[test]
    fn rejects_missing_or_bad_room() {
        assert_eq!(
            parse("https://p2ps.1forgen.site/pair?k=abcdefghij0123456789Ab").unwrap_err(),
            "no-room"
        );
        assert_eq!(
            parse("https://p2ps.1forgen.site/pair?r=short").unwrap_err(),
            "bad-room"
        );
        assert_eq!(
            parse("https://p2ps.1forgen.site/pair?r=abcdefgh123456ij").unwrap_err(),
            "bad-room"
        ); // 0/1 不在字符集
    }

    #[test]
    fn rejects_legacy_key() {
        assert_eq!(
            parse("https://p2ps.1forgen.site/pair?r=abcdefgh234567ij&key=old").unwrap_err(),
            "legacy-key"
        );
        // 带 g= 时的 key= 按 readPairParams 语义不算旧版（有访客凭据就算 v2）。
        assert!(parse(
            "https://p2ps.1forgen.site/pair?r=abcdefgh234567ij&key=old&g=bcdm234567npqrst"
        )
        .is_ok());
    }

    #[test]
    fn rejects_bad_token_and_guest() {
        assert_eq!(
            parse("https://p2ps.1forgen.site/pair?r=abcdefgh234567ij&k=tooshort").unwrap_err(),
            "bad-token"
        );
        assert_eq!(
            parse("https://p2ps.1forgen.site/pair?r=abcdefgh234567ij&k=abcdefghij0123456789?")
                .unwrap_err(),
            "bad-token"
        );
        assert_eq!(
            parse("https://p2ps.1forgen.site/pair?r=abcdefgh234567ij&g=short").unwrap_err(),
            "bad-guest"
        );
    }

    #[test]
    fn uppercase_room_is_lowered() {
        let t = parse("https://p2ps.1forgen.site/pair?r=ABCDEFGH234567IJ").unwrap();
        assert_eq!(t.room, "abcdefgh234567ij");
    }

    #[test]
    fn token_charset_is_url_safe_base64() {
        // 允许 A-Za-z0-9_-，22 位。
        assert!(validate_token("AZaz09--__--__az09__XY").is_some());
        assert!(validate_token("AZaz09++__--__az09__XY").is_none()); // + 不允许
        assert!(validate_token("AZaz09--__--__az09__X").is_none()); // 21 位不行
    }

    #[test]
    fn signal_from_origin_maps_schemes() {
        assert_eq!(
            signal_from_origin("https://x.example").as_deref(),
            Some("wss://x.example/signal")
        );
        assert_eq!(
            signal_from_origin("http://10.0.0.2:8899").as_deref(),
            Some("ws://10.0.0.2:8899/signal")
        );
    }

    #[test]
    fn ws_signal_url_is_accepted_directly() {
        let t = parse("ws://192.168.1.20:8899/signal?r=abcdefgh234567ij").unwrap();
        assert_eq!(t.signal_url, "ws://192.168.1.20:8899/signal");
    }
}
