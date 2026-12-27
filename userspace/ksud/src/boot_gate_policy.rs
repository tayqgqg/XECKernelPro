//! Bootloader-unlock predicate (pure, host-testable — no Android property calls).
//!
//! `ro.boot.flash.locked=0` + `ro.boot.verifiedbootstate=orange|red` is the hard
//! condition. `ro.boot.vbmeta.device_state` is **not published** by some ROMs
//! (Xiaomi Android 17, 2026-12-18 bugreport: getprop and /proc/bootconfig both
//! lack it) — its absence must not be treated as "locked", otherwise the boot
//! gate blocks the engine table forever. An explicit `locked` still vetoes.

/// Decide whether the raw boot triple describes an unlocked bootloader.
pub fn unlock_verdict(flash: &str, verified: &str, vbmeta: &str) -> bool {
    let triple = flash == "0" && matches!(verified, "orange" | "red");
    triple && (vbmeta.is_empty() || vbmeta.eq_ignore_ascii_case("unlocked"))
}

/// 从 `/proc/bootconfig` 或 `/proc/cmdline` 的原始文本里取一个 androidboot 值。
///
/// 两种格式都要吃：
/// - `/proc/bootconfig`: `androidboot.flash.locked = 0`（等号两侧可能有空格）
/// - `/proc/cmdline`: `androidboot.flash.locked=0`（空格分隔的 token）
pub fn raw_boot_value(text: &str, key: &str) -> Option<String> {
    for line in text.lines() {
        let line = line.trim();
        let Some((name, value)) = line.split_once('=') else {
            continue;
        };
        // `/proc/cmdline` 是一整行、多个空格分隔的 token；不能把整行当成一个
        // `key=value`，否则值会吃掉后面的 token。bootconfig 的 `key = value`
        // 行值本身不含空格，这里用这个特征区分。
        let value = value.trim();
        if value.chars().any(char::is_whitespace) {
            continue;
        }
        if name.trim() == key {
            return Some(value.trim().trim_matches('"').to_string());
        }
    }
    for token in text.split_whitespace() {
        let Some((name, value)) = token.split_once('=') else {
            continue;
        };
        if name == key {
            return Some(value.trim_matches('"').to_string());
        }
    }
    None
}

/// 原始 boot 参数里的解锁三元组；只有完整满足 unlocked 才返回。
///
/// 用于属性区已经被 ROM/其他模块改写成 locked/green、但原始 bootconfig/cmdline
/// 仍保留真实 `orange/0` 的设备；真锁设备两种来源都会是 locked/green，不会误放行。
pub fn raw_unlock_triple(bootconfig: &str, cmdline: &str) -> Option<(String, String, String)> {
    let pick = |key: &str| raw_boot_value(bootconfig, key).or_else(|| raw_boot_value(cmdline, key));
    let flash = pick("androidboot.flash.locked")?;
    let verified = pick("androidboot.verifiedbootstate")?;
    let vbmeta = pick("androidboot.vbmeta.device_state").unwrap_or_default();
    unlock_verdict(&flash, &verified, &vbmeta).then_some((flash, verified, vbmeta))
}

#[cfg(test)]
mod tests {
    use super::{raw_unlock_triple, unlock_verdict};

    #[test]
    fn missing_vbmeta_is_tolerated_when_the_rest_is_unlocked() {
        assert!(unlock_verdict("0", "orange", ""));
        assert!(unlock_verdict("0", "red", ""));
        assert!(unlock_verdict("0", "orange", "unlocked"));
    }

    #[test]
    fn explicit_locked_vbmeta_or_locked_flash_still_vetoes() {
        assert!(!unlock_verdict("0", "orange", "locked"));
        assert!(!unlock_verdict("1", "orange", ""));
        assert!(!unlock_verdict("0", "green", ""));
    }

    #[test]
    fn raw_bootconfig_and_cmdline_are_parsed() {
        let bootconfig = "androidboot.flash.locked = 0\nandroidboot.verifiedbootstate = orange\n";
        let cmdline = "console=ttyMSM0 androidboot.vbmeta.device_state=unlocked";
        assert_eq!(
            raw_unlock_triple(bootconfig, cmdline),
            Some(("0".into(), "orange".into(), "unlocked".into()))
        );
    }

    #[test]
    fn raw_locked_or_green_never_looks_unlocked() {
        let bootconfig = "androidboot.flash.locked = 1\nandroidboot.verifiedbootstate = green\n";
        assert_eq!(raw_unlock_triple(bootconfig, ""), None);
        let cmdline = "androidboot.flash.locked=0 androidboot.verifiedbootstate=green";
        assert_eq!(raw_unlock_triple("", cmdline), None);
    }
}
