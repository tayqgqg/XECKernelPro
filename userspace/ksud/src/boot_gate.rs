//! Bootloader gate for the built-in engine table.
//!
//! The boot-state pass ([`crate::bootstate::apply`]) rewrites `ro.boot.*` to the
//! locked view before any module script runs, so the gate has to be decided from
//! the **real** values **before** that rewrite. [`capture`] does exactly that and
//! persists the verdict; every later reader uses [`state`].
//!
//! Only a coherent unlocked triple enables the engine table:
//! `ro.boot.flash.locked=0` + `ro.boot.verifiedbootstate=orange|red` +
//! `ro.boot.vbmeta.device_state=unlocked`. Everything else — a genuine lock,
//! 免解 (root on a locked bootloader), 环境隐藏TEE (spoofed/ambiguous TEE view)
//! or a 临时 unlock that did not produce the full triple — is treated as locked
//! and keeps every engine off. SUSFS is not part of the engine table and is
//! unaffected by this gate.

use const_format::concatcp;
use log::{info, warn};
use std::fs;
use std::path::Path;

use crate::defs;

/// `unlocked=1|0` plus the raw triple it was derived from.
pub const GATE_PATH: &str = concatcp!(defs::WORKING_DIR, ".boot_gate");

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum State {
    Unlocked,
    Locked,
}

impl State {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Unlocked => "unlocked",
            Self::Locked => "locked",
        }
    }
}

fn prop(name: &str) -> String {
    crate::utils::getprop(name).unwrap_or_default()
}

use crate::boot_gate_policy::{raw_unlock_triple, unlock_verdict};

/// Decide the gate from the live property area. Must run before
/// `bootstate::apply()` rewrites it.
pub fn capture() -> State {
    let mut flash = prop("ro.boot.flash.locked");
    let mut verified = prop("ro.boot.verifiedbootstate");
    let mut vbmeta = prop("ro.boot.vbmeta.device_state");

    if flash == "0" && matches!(verified.as_str(), "orange" | "red") && vbmeta.is_empty() {
        warn!(
            "boot_gate: ro.boot.vbmeta.device_state missing; treating flash.locked=0 + verifiedbootstate={verified} as unlocked"
        );
    }
    let mut unlocked = unlock_verdict(&flash, &verified, &vbmeta);
    if !unlocked {
        // 属性区可能已经被 ROM/PIF/其他模块改写成 locked/green。原始 bootconfig
        // 与 cmdline 在本函数调用时还没被 bootstate 改写，拿它们再做一次真值校验；
        // 只有原始三元组完整满足 unlocked 才翻案，真锁设备仍保持 locked。
        let bootconfig = fs::read_to_string("/proc/bootconfig").unwrap_or_default();
        let cmdline = fs::read_to_string("/proc/cmdline").unwrap_or_default();
        if let Some((raw_flash, raw_verified, raw_vbmeta)) =
            raw_unlock_triple(&bootconfig, &cmdline)
        {
            warn!(
                "boot_gate: property triple looked locked/ambiguous (flash={flash:?} verified={verified:?} vbmeta={vbmeta:?}), but raw boot params are unlocked; using raw values"
            );
            flash = raw_flash;
            verified = raw_verified;
            vbmeta = raw_vbmeta;
            unlocked = true;
        }
    }

    let verdict = if unlocked {
        State::Unlocked
    } else {
        State::Locked
    };
    // The property view is rewritten to the locked view by bootstate::apply(),
    // so a second capture in the same boot (late-load after the pass ran, a
    // manual `late-load` rerun) would read the spoofed triple. Never downgrade
    // an unlocked verdict that this very boot already produced.
    if verdict == State::Locked && state() == State::Unlocked {
        info!("boot_gate: keeping the unlocked verdict captured earlier this boot");
        return State::Unlocked;
    }
    let boot_id = current_boot_id();
    let body = format!(
        "unlocked={}\nboot_id={boot_id}\nflash={flash}\nverified={verified}\nvbmeta={vbmeta}\n",
        u8::from(unlocked)
    );
    if let Err(error) = write_atomic(Path::new(GATE_PATH), &body) {
        warn!("boot_gate: persist {GATE_PATH} failed: {error:#}");
    }
    info!(
        "boot_gate: {} (flash.locked={flash:?} verifiedbootstate={verified:?} vbmeta={vbmeta:?})",
        verdict.as_str()
    );
    verdict
}

/// Gate verdict captured on this boot. A missing file, an unreadable one, or a
/// verdict from a different boot id all mean locked: the conservative side is
/// "engines off", never "engines on".
pub fn state() -> State {
    let Ok(text) = fs::read_to_string(GATE_PATH) else {
        return State::Locked;
    };
    let mut unlocked = false;
    let mut boot_id = String::new();
    for line in text.lines() {
        if let Some(value) = line.strip_prefix("unlocked=") {
            unlocked = value.trim() == "1";
        } else if let Some(value) = line.strip_prefix("boot_id=") {
            boot_id = value.trim().to_string();
        }
    }
    if !unlocked || boot_id.is_empty() || boot_id != current_boot_id() {
        return State::Locked;
    }
    State::Unlocked
}

fn current_boot_id() -> String {
    fs::read_to_string("/proc/sys/kernel/random/boot_id")
        .map_or_default(|value| value.trim().to_string())
}

/// True only when the engine table may run on this boot.
pub fn engines_allowed() -> bool {
    state() == State::Unlocked
}

fn write_atomic(path: &Path, body: &str) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("tmp");
    fs::write(&tmp, body.as_bytes())?;
    fs::rename(&tmp, path)
}
