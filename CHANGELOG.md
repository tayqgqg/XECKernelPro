# 更新日志

本文件记录 XECKernel Ultra 管理器的用户可见变更。历史版本由 CI 的 `generate_release_notes` 自动汇总，本文从全局 UI 重写（XEC Fluid Glass）开始做人工整理。

---

## v31493 · 2026-12-27 · 将 OMK / boot_gate 修复并入普通版更新

`31491-Max特别版` 是按原包改名发布的 v31491，不含 v31492 的修复，且 `versionCode`
同为 31491，普通版用户收不到更新。本版把 v31492 的三项修复原样并入普通版：

- `boot_gate::capture()` 在属性三元组像 locked 时回退读取原始 `/proc/bootconfig` 与
  `/proc/cmdline`，只对 `flash.locked=0 + verifiedbootstate=orange|red` 翻案，真锁仍 locked。
- 管理器自愈不再被旧 `.boot_gate` 的 KeyboxGate UNKNOWN 拦住；实际启动仍由 `xudc` 的
  Rust boot_gate 把关。
- `TeeEngineHealth` 读取 target.txt 中的管理器注入状态；未注入时不再把真实 TEE 证明
  当成 OMK 失败，已注入时仍做完整证明校验。

`versionCode` 31493 高于普通版 31491 与已撤包的 31492，普通版可直接在管理器内收到更新。

---

## v31492 · 2026-12-27 · 修复解锁设备被误判 locked 导致 OMK 不启动、OMK 误报异常

两处 OMK 可用性问题：

- **解锁设备被 boot_gate 误判成 locked**：部分 ROM/模块会先把 `ro.boot.flash.locked` /
  `ro.boot.verifiedbootstate` 写成 locked/green，`boot_gate::capture()` 只读属性就会
  得到一个伪 locked 三元组，随后 `engine-gate.sh` / `TeeEngineStartup` 认为设备真锁，
  OMK 整条引擎不启动。`capture()` 现在在属性判定为 locked 时回退读取本次启动的原始
  `/proc/bootconfig` 与 `/proc/cmdline`；原始三元组为 `flash.locked=0 +
  verifiedbootstate=orange|red` 才翻案，真锁设备仍保持 locked。
- **OMK 健康检查误报**：管理器默认不加入 OMK 注入范围，`TeeAttestation` 在管理器进程里
  拿到的是真实 TEE 证明，解锁设备必然 `deviceLocked=false` / 启动状态未验证。`TeeEngineHealth`
  现在读取 target.txt 里的管理器注入状态：未注入时不再用真实 TEE 证明判定 OMK 失败，
  只按引擎树 / keymint 进程 / keystore2 注入 / keybox / 检测器路由 / OMK 文件一致性判定；
  真被 OMK 注入时仍保留现场证明校验。
- **管理器自愈不再被更严格的 KeyboxGate 拦住**：`TeeEngineStartup` 去掉了 KeyboxGate
  的启动前检查（旧版 `.boot_gate` 缺少 raw triple 时 KeyboxGate 会判 UNKNOWN，导致
  引擎没跑时管理器也不修复）；真正的启动闸门仍由 `xudc builtin start` 的 Rust boot_gate
  把关，keybox 写入路径继续使用 KeyboxGate。

---

## v31491 · 2026-12-26 · 修复 v31489 合并 root 探测导致的「守护组件缺失」误报

v31489 把 root 侧 4 条探测合并成一个 shell 脚本，但用了 `ShellUtils.fastCmd`——libsu 的
该 API **只返回输出的最后一行**，`XDAEMON` / `XSUSFS` / `XVARIANT` 全被丢掉，
`probeRootDetails()` 返回 null：首页误报「守护组件缺失（/data/adb/xudc）：内置模块不会
生效，请重新安装完整包并重启」，同时 SUSFS 显示「未检测到」。

- `probeRootDetails()` 改为 `shell.newJob().add(script).to(ArrayList<String>(), null).exec().out`
  读取完整行列表，再解析四个 `X*=` 标记；恢复 v31489 之前的守护组件 / SUSFS 判定。
- `scripts/test_startup_perf.py` 增加守卫：root 探测不得再用 `fastCmd(shell, script)`。

---

## v31490 · 2026-12-26 · 打开应用不再自动显示刷新转圈

针对「刚打开应用还是会有刷新」的残留：`HomeViewModel.refresh()` 原来不管谁触发都先把
`isRefreshing` 置 true —— init、rootReady、probeSettled、首次进入首页、回前台这些
自动刷新都会让顶栏转圈/下拉刷新条出现。现在只有用户主动下拉或点刷新才 `showIndicator = true`，
自动刷新一律静默在后台做；`isRefreshing` 在状态更新时保留当前值，不再被 `baseState.copy`
提前打回 false。

---

## v31489 · 2026-12-26 · 首页 root 探测合并为一次 shell 往返

继续压缩冷启动首页的等待时间：

- `HomeViewModel.buildState()` 里原本顺序执行 4 条 root shell 命令（守护组件存在性、`susfs version`、`susfs variant`、`getenforce`），每条都要等 shell 队头；现在合并成一个脚本、**一次往返**取回全部事实。
- `getenforce` 在脚本内加 `timeout 3` 兜底；脚本整体失败时仍回退到逐条探测/Unknown，不会把“读不到”误报成正常。
- `scripts/test_startup_perf.py` 增加守卫，防止 root 侧探测再被拆回多条 shell 命令。

---

## v31488 · 2026-12-26 · 移除提权控制台

提权控制台（GhostLock 一键提权 / 手动 profile / Bootloader 解锁卡片）整屏下线：

- 设置页不再有「越狱（临时 Root）」入口，安装页的「提权更新」安装方式一并删除；`Route.Privilege`、`PrivilegeScreen` 及其状态/动作接线全部移除。
- 提权控制台专用的 55 条文案（`privilege_*` / `bl_*` / `permanent_*`）与主题文案目录同步清理。
- 自动重放服务保持不变，但「内核 profile 不匹配」通知改为说明自动提权已停止，不再引导进入已删除的提权页。
- 新增 `scripts/test_privilege_ui_removed.py` 守卫，防止这套界面被重新接回设置页或安装页。

---

## v31487 · 2026-12-26 · 启动加载专项优化（进入管理器不再久等）

针对「现在进管理器就要加载好久」的排查与修复；根因是冷启动关键路径上串了多段可长达数十秒的阻塞等待：

- **首页刷新不再等待 TEE 体检与版本检查**：`HomeViewModel.refresh()` 先落基础状态并立即收起刷新指示器；TEE 健康评估（keybox 校验最长 8s + 现场证明 8s）与版本/下载量检查移到后台独立协程，各自拿到结果后再更新状态。root 就绪后的引擎自检与自动换箱延后 1.2s 并在独立协程执行，不再和首屏刷新串行、抢 root shell。
- **版本检查加硬超时与缓存**：更新检查改用独立 OkHttp 客户端（连接 3s / 读取 4s / 整次 6s），不再继承全局无超时客户端；进程内成功结果缓存 5 分钟、失败 60 秒，普通刷新命中缓存，只有手动下拉/顶栏刷新强制重查。
- **进程启动不再做与首屏无关的重扫描**：`KernelSUApplication.onCreate` 不再创建 `SuperUserViewModel` 并 `loadAppList()`（等待 root shell 最长 20s + 绑定 KsuService 20s + 遍历全部包，且结果界面拿不到，纯属冷启动白等）；超级用户页首次打开时按需加载，底栏徽标仍走内核 allowlist。
- **冷启动预载整体后移**：`MainScreen` 启动预载延后 800ms 再做，exec 白名单 / uname 伪装重放切到 IO 线程，去掉阻塞式的超级用户应用列表 `join()`；`HorizontalPager` 的预组合页数由 3 降为 1，首帧不再一次性组合 4 个主分页。
- **主线程瘦身与启动画面**：`StealthEntrance.repair` 的 PackageManager 查询/改写移到后台线程；首页公告与自动换箱延后 700ms 并各自独立协程；系统 splash 最短停留 500→300ms、应用内启动画面 900→450ms。

---

## v31486 · 2026-12-25 · TEE 引擎启动与 keybox 拉取修复

针对「部分设备引擎起不来、一键修复后仍拉不到 keybox」的排查修复：

- **装过上游 Oh My Keymint 模块的设备，内置引擎被自己的脚本劝退**：`yield_external_engines()` 的让位名单补上 `oh_my_keymint` / `ohmykeymint`（写 `disable` + 压制标记，关掉内置引擎时原样放回）；`stop_previous_run()` 的进程标记覆盖 `/data/adb/modules/` 下的旧引擎进程；内置 `tricky_store` 的 `service.sh` / `post-fs-data.sh` 不再因外部 OMY 模块而 stand down。
- **一键修复 / 重启引擎的 keybox 步骤走错路径**：`TeeDiagnostics.refreshKeybox()` 从 `ta-enhanced keybox fetch`（只访问 GitHub 上游源，国内基本全失败）改为 `KeyboxCloudIssue.issueLatest(manual = true)`，与密钥池云端签发、WebUI、刷机后签发共用同一条链路（真实 boot gate + 国内镜像 + 本地链/根/有效期校验 + 原子写 carrier/OMK）。
- **Magisk 残留导致 service 阶段跳过所有用户模块脚本**：`run_stage("service")` 的强制分支从 `has_magisk_installed()` 改为 `foreign_magisk_owns_modules()`，与 post-fs-data 口径一致；内核态设备上的 `/data/adb/magisk*` 残留不再让用户模块的 `service.sh` 整轮不执行。
- **TA_enhanced 每轮开机删除 `module.prop` 触发整棵内置树重写**：不再在非 Magisk 环境删除 `$MODPATH/module.prop`，内置树安装戳校验恢复稳定。

---

## v31485 · 2026-12-24 · 透明档覆盖补漏（第二层 UI / 统计条 / 主题商店 / 画布弹层）

31484 之后又扫了一遍仍在透明档"平涂或干脆不透明"的容器，这一版补齐：

- `XcStatStrip`（三格数据条）改走玻璃板。
- 第二层（nova / Suki）UI 的 `SukiCard` 与 `SukiOutlinedCard` 接入玻璃板，填充色仍用 Suki 自己的 `sukiSurface()`；标签、图标砖等嵌套小元素保持原样。
- 主题商店三个页面（列表 / 详情 / 资料库）里写死的 `Xc.colors.surfaceMuted` / `Xc.colors.surface`（不随组件透明度缩放）改成 `Xc.surfaceMuted` / `Xc.surface`，透明档不再出现"卡片是玻璃板、里面的块却是不透明灰块"。
- 画布编辑器的底部面板与对话框 `containerColor` 从不透明 surface 改成跟随组件透明度。

---

## v31484 · 2026-12-24 · 透明档全组件覆盖 + 首页画布布局能力

### 透明档全组件覆盖
31483 只把 `Xc8Panel` 与 Card 体系换成了玻璃板，其余容器在透明档仍是一层平涂 + 细边，观感割裂。这一版统一：

- 新增 `Modifier.xPlateIfTranslucent(shape)`：透明档画玻璃板，不透明档原样返回（调用点自己的实色 + 描边不变）。
- 接入的容器：`XcCard`（减量 XEC 卡）、`Xc8Dock` 贴边底栏与浮动底栏、`Xc8Controls` 输入框、`Xc8Picker` 弹层、`XGlassDialog` 弹窗、`ClearGlass` 无 backdrop 兜底分支、首页状态块、调色板页、画布编辑器的提示条与组件行。
- 面板里的行、按钮等嵌套元素保持透明，不再与板面双重叠加。

### 首页自定义画布：布局能力
- 画布新增**分栏**：单列（默认，与旧版逐像素一致）/ 双列网格。
- 每个组件新增**宽度**（半宽 / 整行，双列时生效）与**最小高度**（自适应 / 小 96dp / 中 132dp / 大 180dp）。
- 新增 `HomeCanvasLayout`：首页与编辑器预览共用同一套折行逻辑（按 span 折行、行尾补空白），预览即所得。
- 存储仍是 `schemaVersion = 1`，新字段可选且由 `normalize()` 夹紧：旧存档照常读，新存档在旧版本上退回单列整行。

---

## v31483 · 2026-12-24 · 半透明面板继续加实（31482 仍然偏空）

31482 出来之后反馈仍然「空」，这一版把半透明档直接做成接近实板：

- 遮罩浓度下限 0.34 → **0.62**（有壁纸/背景时）；背后没有东西可透时 0.62 → **0.86**。
- 玻璃板：渐变幅度加大（顶 +22% / 底 −12%）、顶内侧高光 0.55 → 0.85、投影 8dp → **16dp**（环境 0.18 / 聚光 0.30）。
- 描边从一圈等亮度 1dp 改成 **上亮下暗的 1.5dp 渐变描边**。
- 半透明面板里的行分隔线改成看得见的实线（原来跟着亮边淡掉，分组会散）。
- 亮边浓度浅色档 0.50 → 0.72、深色档 0.26 → 0.36（板面实了之后边可以更亮）。

---

## v31482 · 2026-12-24 · 半透明组件重做：玻璃板有厚度了

反馈：开了「组件透明 / 背景板透明度」之后，面板只剩一层很淡的平涂 + 一圈细边，压在壁纸上像一块雾，整页看着很空。

- 新增 `xTranslucentPlate`：半透明面板改为**玻璃板**画法 —— 纵向渐变底（顶亮底暗）+ 贴顶内侧高光线 + 底内侧暗线 + 外投影 + 1dp 亮边。全部不依赖 backdrop 采样，关掉模糊的设备上同样成立。
- `Xc8Panel` 与 `xGlassBody`（Card 体系）的半透明分支统一走这套画法，观感同源。
- 面板里的行不再自己铺同色半透明（原来行比面板更实，叠出一块块色斑）；按下态不变。
- 遮罩浓度下限 0.22 → **0.34**；亮边浅色档 0.62 → 0.50（原来一圈白线太硬）。
- **背后没有东西可透时**（没设壁纸 / 纯色背景）下限抬到 **0.62**：透明的意义是透出后面的东西，后面只有纸色时把面板降到 34% 只会让整页糊成一片。
- `XcTheme` 新增 `backdropPresent`（MainActivity 按全局背景 / 壁纸设置下发）。

---

## v31481 · 2026-12-23 · 新增迅雷云盘下载渠道

- 官网首页 / 产品卡 / version.json 增加**迅雷云盘**入口：`https://pan.xunlei.com/s/VP9XRrM5aM-E-0NTjNnhuVB2A1`，提取码 `jcjk`。国内直链或 GitHub 拉不动时用户多一条下载路。
- `version.json` 新增 `xunlei: {url, code}` 字段（旧版管理器忽略未知字段）。
- 管理器：首页「有更新」卡片新增一行「迅雷云盘备用下载（提取码 jcjk）」，点击打开分享页；站点/GitHub 两条更新源都会补上该入口（`CloudLinks.XUNLEI_URL/CODE`）。
- 说明：迅雷分享是只读的，新包的上传需要账号（维护者手动或本地脚本）；链接只作为分发入口。

---

## v31480 · 2026-12-22 · Zygisk 不再把本内核识别成旧版 KernelSU

- 内核 `ioctl KSU_IOCTL_GET_INFO` 对非管理器调用者改回报告**真实** `KERNEL_SU_VERSION`（当前 31480）。此前为了兼容 2023 年那代只走 prctl 的 Zygisk Next（它把 >20000 判 Abnormal），统一收敛成 11999；而现在的 Zygisk Next 1.x / ReZygisk 改走 ioctl，按「KernelSU 1.0+」判最低版本，于是把 11999 判成「KSU 版本太低」，模块卸载/denylist/命名空间接管被降级。
- `prctl CMD_GET_VERSION` 与 legacy ioctl 仍保持 11999，继续兼容旧代消费者；管理器本来就拿真实版本。
- 这是内核改动：需要刷新 AK3 卡刷包或重新修补 boot/init_boot 写入新 LKM，只更新管理器 APK 不生效。详见 `docs/release/zygisk-version-31480.md`。

---

## v31479 · 2026-12-21 · 模块刷写/生效/卸载与密钥箱修复

- **刷写失败**：修复 N-24 —— 安装锁的「祖先持锁」判定把当前进程也算祖先，导致 
ecover_install_guards() 在取锁后恒跳过，崩溃留下的 install_guard journal 永远无法恢复、同一模块永久刷不进。改为严格父进程链；纯逻辑抽到 install_lock.rs 并新增 3 个 host 测试。嵌套安装改用独立 KSU_INSTALL_TMPDIR + BOOTMODE=true，不再互相删 /dev/tmp。管理器 FlashEffect 捕获异常并落到失败页，不再卡「刷写中」。
- **模块不生效**：is_safe_mode() 不再读 ROM 的 persist.sys.safemode/
o.sys.safemode（残留 1 会 disable_all_modules 并跳过全部阶段）；Magisk 残留只在挂载态才让位（内核态不再因 /data/adb/magisk* 跳过整条流水线）；magic mount 的 system/<part> 改按「/<part> 是真目录」hoist（GKI 上 vendor/product 等文件之前挂到不存在的路径）；metamodule 被禁用或缺 metamount.sh 时回退内置 magic mount（NoMount 类 bootloop 后不再「全部模块不挂载」）；单个模块激活失败不再中断其它模块。
- **无法卸载**：modules_update 里的未激活模块现在可直接卸载；undo-uninstall 同时清 pending 标记；.activation 备份改为三态恢复并在卸载/清理时删除（不会把已卸载模块「复活」）；.gc-* 先清理、journal 逐条恢复互不阻塞；
emove 标记用 create-new/no-follow 创建。
- **签发密钥「都是吊销」**：镜像 /d/keybox/xec 之前把已过期的 Yurikey72 与 Yurikey58 合并在一个文档里，引擎要求整份文档所有 key 都有效 → 整箱校验失败，表现为「可能已吊销」。keybox_mirror.py 现在丢弃 7 天内过期的箱子，重建后是单箱 Yurikey58（已上传并回读校验）。管理器把 set-custom 的所有失败统一显示成「可能已吊销」的问题已记录，本地校验不查吊销、引擎离线状态表只有 ≤32 位序列号（Yurikey58 叶子 39 位）也一并记录，需要后续接入在线状态/完整名单。
- 详见 docs/release/module-recovery-31479.md。

---

## v31478 · 2026-12-19 · 上游同步、嵌套模块安装修复与锁重入加固

- **嵌套模块安装修复**（「无法刷写模块」）：安装器模块在 `customize.sh` 里再调 `ksud module install` 时，外层安装持有的 `install_guard/.lock` 让内层 `flock` 拿到 `EAGAIN`（`module mutation busy: Try again (os error 11)`）。`lock_install_mutations()` 在 flock 失败时改为核对 `/proc/locks`：只有锁的持有者确实是本进程的祖先进程、且 dev+inode 与 `.lock` 完全一致时，才复用外层事务（返回无锁句柄）；`recover_install_guards()` 同样只在此时跳过，避免回滚外层进行中的 guard journal。不能用环境变量冒充（N-21）：去掉了 `KSU_INSTALL_MUTATION_LOCK_HELD` 这个可伪造的 env 旁路，`su -c` 清空环境也不影响判定。
- **上游 KernelSU 同步**（tiann/KernelSU 至 `aa2bf79f`，2026-12-18）：`cap_capable` 改 kallsyms 函数指针（android17 GKI ≥ 6.18.32 LKM 链接修复）；`KSU_IOCTL_SET_SEPOLICY` 需 AVC `security:security load_policy`；logd 读 xecpro 进程属性；android17-6.18 `ANDROID_GKI_VFS_internal` 命名空间；音量上键 ×3 → fastbootd 救援（`KSU_IOCTL_CHECK_FASTBOOTD`）；`prop-rs-android` 升级；soft reboot 重置 `crashrecovery.rescue_boot_count`；uapi SPDX 头；`install_module` 的安全模式门槛（只认内核判定）。详见 `docs/release/upstream-31477.md`。
- **文档回填（N-3/N-20）**：README / README_ZH 的 latest 版本行更新、GKI 矩阵 `android17-6.18` 标为可用（8 个 GKI 镜像，5.10 – 6.18）；本 CHANGELOG 补齐 31469–31478；SECURITY_AUDIT 版本行更新。
- 验证：Android-target `cargo clippy`/`cargo check --tests` 通过（aarch64-linux-android），kernel 回归 11 组 PASS，uapi 镜像一致。

## v31477 · 2026-12-19 · 上游同步 + 嵌套安装修复（初版）

- 上游同步（同上 `aa2bf79f`）；首次引入基于 env 的嵌套安装锁重入（后于 31478 按 N-21 改为仅验证祖先持锁）。

## v31476 · 2026-12-18 · 超级用户列表超时/回退 + sucompat 编译修复

- `SuperUserViewModel` 单次扫描 30s 超时；`KsuService` 隐藏 API 不可用时回退公开 `getInstalledPackages`。
- `sucompat.c` 去掉 `task_work_cancel` 调用（stable 线签名分叉），改由 task_work 返回用户态自 free。

## v31475 · 2026-12-18 · TEE 健康、boot gate 容错、重启入口、keybox HTTP 放行

- boot gate 容忍缺失 `ro.boot.vbmeta.device_state`；KeyboxGate 同口径；TEE 健康判定显示真实原因；ReZygisk 不再每次开机写 disable；flash 成功页加「重启生效」文字按钮；KeyboxFeedPolicy 放行第一方 HTTP 镜像；nova 首页恢复重启菜单。

## v31474 · 2026-12-18 · 液态玻璃 nova 导航栏

- `SukiNavBar` 胶囊 + 透镜指示器 + 拉伸；nova 层启用壁纸背景。

## v31473 · 2026-12-18 · 超级用户列表重试

- `getAppList` 根 shell 等待 20s + 连接超时 20s + 最多 3 次重试（1s/2s 退避）；失败给错误文案，进入/恢复页面自动重载，单包失败跳过。

## v31471–v31472 · 2026-12-18 · 默认停用随包 ReZygisk、遮罩 UI

- 随包 KMI 的 ReZygisk 默认停用（opt-in `.enable-zygisk`）；全透明档改薄纱遮罩 + 亮边。

## v31469–v31470 · 2026-12-17–18 · su 环境隔离、SELinux access oracle

- `su -c` 使用最小固定环境（`env_clear` + 启动时快照）；SELinux hide 增加 `access` oracle 与 ReZygisk 相关位遮蔽。

---

## v31468 · 2026-12-17 · 第三版审计整改（S-1～S-4 + M/L）

> 第三版《审计.md》（31467 基线，652 行）逐项处置。以下为相对 31467 的变化摘要；逐项证据见 `docs/audit-response-2026-12-17-v3.md`。

### 安全（严重项）

- **S-1 上传口令不再编入 APK**：轮换 2026-12-16 泄露的 OpenList 上传账号口令并删除 GitHub Actions 的 `XEC_UPLOAD_USER/PASS` secret；`BuildConfig` 不再包含这两个字段。上传账号改为在「设置 → 上传账号」运行时录入，用 Android Keystore AES-GCM 加密保存。新增 `scripts/check_apk_secrets.py`：解包 APK 扫 `classes*.dex`/`resources.arsc`/`assets`，匹配 `Xup-` 前缀、旧账号、`--forbid-env` 与 canary；已接入构建与发布 job，31467 旧包实测能检出，新包须通过。
- **S-2 TEE 证明语义**：`TeeAttestation` 改为 SPKI 钉扎（仅 Google / Google RKP 根 SPKI 才 `googleRoot=true`，不再看 Subject DN 字符串）并逐级验签；`KeyDescription` 解析 attestationChallenge，与本次 32 字节随机挑战做常量时间比对；`TeeEngineHealth` 要求 `securityLevel ∈ {TEE, STRONGBOX}` 且 challenge/chain/SPKI 全通过，新增 SOFTWARE/UNKNOWN 等失败原因。修复/刷新后清 `TeeAttestation` 缓存；诊断弹窗加“重新探测”。
- **S-3 发布合规**：`versionName` 改为与 tag 同口径 `v<versionCode>-<short8 sha>`，`check_version_monotonic.py` 校验 Manifest versionName==tag；重写 `SECURITY_AUDIT.md` 为 31468 状态并明确 6 项外部 RELEASE BLOCKER；更新 `TEST_REPORT.md`/`ARCHITECTURE.md`/`UNRESOLVED_ISSUES.md` 基线；`THIRD_PARTY_NOTICES.md` 移除不存在的 `keychain-check.apk`、`fresh-main` 改为发布线；本 CHANGELOG 补齐 31457–31468；`docs/remote-module-signing.md` 去掉本机 `_scratch` 路径；`check_version_monotonic.py` 在无 `.git` 快照下用内置历史表校验。
- **S-4 TA daemon 默认不联网拉 keybox**：`KeyboxConfig::default().enabled=false`；`service.sh` 首次配置显式关闭并记录日志；`keybox::fetch()` 在任何联网/写入前检查 `.keybox-user-managed` 与真实 `.boot_gate`（unlocked=1 且 boot_id 与当前一致）；`custom_url` 仅允许 HTTPS；`REMOTE_PRIORITY` 由 `/data/adb/.xudc_secure/remote_priority_off` 派生，安全补丁 2 小时固定默认生效；`TA_enhanced/NOTICE.md` 同步。

### 适中项

- **M-1 管理器与验机工具**：产品决定管理器自身不注入（走真实 TEE 自检），`wu.keyChain.test` 验机 APK 不随包。从 `target.baseline.txt` 移除 `wu.keyChain.test`，从 `more-exclude.json` 移除 `com.xecpro.kernel`，删除死代码 `addVerifierToTarget`/`setRemotePriority` 与 `target_autofill.sh`。
- **M-2 exec 策略**：`XecBootReceiver`/`BootCompletedReceiver` 在 `USER_UNLOCKED` 与 `MY_PACKAGE_REPLACED` 后台重放 `ExecPolicyStore.pushAll` + `UtsSpoofStore.pushAll`；`set()` 先推内核成功再写 prefs；`AppProfileScreen` 仅 `ok==true` 才显示已限制；文案统一为“含 `/` 必须绝对路径逐字节匹配；否则 basename（PATH）”；安全选项移除 `-p/--preserve-environment`。
- **M-3 自动 keybox 更新重试**：仅成功检查后置 `checkedThisProcess`；FeedBlocked/Skipped/Failed 可重试（失败保留 30 分钟退避），测试覆盖拦截后重试、gate 延迟后重试、失败窗口、成功写 last_check。
- **M-4 更新通道**：`version.json` 新增 `sha256`（来自 Release digest）；`Downloader` 解析 sha256、`pickLatestApk` 跳过 prerelease；更新弹窗展示来源/摘要；下载后校验。
- **M-6 keybox 写入**：`applyBytes`/`installOmkCopy` 收敛为事务内路径并复核 gate，删除无调用者的公开入口；Manager 事务 shell 使用与引擎相同的 `/data/adb/tricky_store/.keybox-update.lock` flock。
- **M-8 CI 触发与守卫**：clippy/rustfmt/shellcheck 增加 `codex/next-31455` 触发；`host-kernel-tests` 增加 tee reliability、keybox freshness、server secrets、uapi mirror、workflows、APK secret scan 等步骤；lint baseline 注释与真实数量对齐。
- **L-1/L-2/L-6/L-8**：清理死代码；`su.rs` 恢复 `env_clear` + 最小固定环境（PATH 不继承调用方）；keybox “单箱 + 外部 feed”文案统一；诊断/自动更新可见性补强；R-08/R-09 旧回应结论在 v3 文档中更正。

---

## v31467 · 2026-12-16 · 第二版审计整改（R-01～R-20）

- 内核：关闭受限 `su -c` 元字符/argv 绕过（R-01）与 exec 失败后 root cred 残留（R-02）；late-load 补 SELinux hide（R-14）。
- 管理器/网络：恢复全局禁明文，Hub 登录/注册/短码与上传仅 HTTPS 且默认失败关闭（R-03）；真实 `.boot_gate` + boot_id（R-06/R-07）；证明挑战进健康度（R-08）；自动更新重试/锁/健康检查补强；诊断弹窗迁 XDialog；上传凭据当时仍由 CI 注入 BuildConfig（31468 移除）。
- 引擎：`xudc keybox omk/check` 从 live 派生 OMK 并三副本校验（R-04）；bootstate 延迟到证据就绪（R-05）；`XEC_KEYBOX_FEEDS`/`XEC_KEYBOX_HTTP_HOSTS` 默认空（R-09，引擎侧仍有 TA daemon 默认联网，31468 修正）；挂载态 su daemon worker + 32 并发（R-12）。
- 默认分支切换为 `codex/next-31455`（R-13）；恢复 module-archive 7/7、module-config 1/1；`--privileged` 保留 3 处；OMY 外部授权仍为残余。
- 发布 `v31467-321d0897`（13 资产；CI 27/27）；官网与 `version.json` 更新。

## v31466 · 2026-12-16 · 第一版审计整改（S-01～S-08 等）

- 远程模块发布签名 + SHA-256（S-05）；DDK 镜像固定 digest、release 依赖 xudc host tests；BTF 冲突枚举值拒绝；bootstate 绑定 live TEE 健康；移除 boot 分区保护（误伤）；keybox 签发/OMK SEC1 修复。

## v31465 · 2026-12-15

- 工作流 Action 固定 commit SHA、移除 `secrets: inherit`；Tee 载体 SELinux 规则收敛为具体权限集；OMY 授权记录版本对齐 1.3.0；TEE 健康/诊断接入；修复 keybox 签发失败与 ta-enhanced 路径。

## v31464 · 2026-12-14

- 移除 boot 分区保护（启动卡死/误回滚）；keybox 候选统一 SEC1 EC 密钥；输入 hook 在 late-load 不再误卸载；发布记录与项目复核文档。

## v31463 · 2026-12-13

- 官网首页以 TEE 引擎为先；服务器 keybox gate 修复；清理死 keybox 代码；Maple 3.5.2 复核。

## v31462 · 2026-12-13 · 第一版审计整改与 UI 修复

- 管理器 UI 风格切换锚定弹窗、EC 参数/序列边界修复、OMK SEC1 与 carrier PKCS8 兼容；keybox 应用计数；关闭安全模式；late-load 隐藏符号。
- 2026-12-13 当晚还发布了多个 v31462 候选修复（b0be3a2c / 496e3c1c / 34748bf8 / 17253e0f / 1368d5b6 / 7d0680f7），最终以 7d0680f7 为准。

## v31461 · 2026-12-11 · 后端第三轮审计与 31460 整改

- 后端三轮审计（31461 基线）：keybox gate、OMK 注入范围、bootstate 与 TEE 健康、发布资产摘要复核；修复分区扫描（真实设备名表规模）、compat LSM ioctl 校验、TEE 自愈/探测器范围、keybox pool 校验、HMA-OSS 导航等。

## v31460 · 2026-12-06

- 后端第二轮审计修复（UAPI/启动事务/模块归档/守卫与 CI）；AVC SID 延迟到策略加载后设置、late-load AVC spoof、SUSFS app-path 选择器。

## v31459 · 2026-12-05

- 引导事务误回滚修复、Maple 3.0.0 适配、主题商店 1:1、新图标；SUSFS app-path 选择器、隐身入口恢复。

## v31458 · 2026-12-05

- 公告弹窗与云端索引、keybox 到期自愈、TEE 硬化；移除分区保护（误伤）前的 TEE 诊断收集与 keybox feed 加固。

## v31457 · 2026-12-01

- keybox 到期窗口与 syscall 时延边界修复；TEE 探测器 ID 自动发现；分区扫描 host 回归。

---

## v31456 · 2026-11-30 · 现场事故修复：keybox 到期窗口 / syscall 时延边界

> 类型：故障修复 + 时序侧信道处置（无 UAPI 变更；真机未验证）

### TEE 项大面积爆红（现场 11-30 14:40–19:17 截图）

两类成因分别处置：

1. **31454 的到期日事故**：31454 只有一份 Yurikey72，叶子 2026-12-01 02:19 UTC 到期；
   ta-enhanced 的 `days_until` 向下取整，所以从 **11-30 10:19 CST（剩 <24h）** 起
   days=0 → `_route_decision` 判 `off days=0-expired` → 检测工具被剥出 target.txt
   拿到真实 TEE，同时回锁伪装仍说已锁 → 「证明与启动命令行不符 / TEE 启动状态侧信道 /
   引导锁状态分级 / 硬件锁定状态」。**升级 31455/31456 并重启即可消失**。
2. **31455 的多箱首启窗口**：随包池的 health 取 `min(leaf_days_left)`，选箱器在首启
   TA 未 stage 时不可用，live 仍是整份池 → 主箱 0 天时首轮路由仍会误判 off。
   31456 修复：选箱失败时把池的**最后一份**长期箱先落成单箱（`install_last_box_from_pool`）；
   `_route_decision` 对"多箱池 + ok=1 + days<1"按池最后一份可用处理为 `on pool-fallback`；
   选箱/换箱优先 RKP 根（旧回退箱只作上游断供临时态）；当前 live 非 RKP 时即使剩余天数
   很多也按小时轮询镜像，上游换新 RKP 箱后自动升级（修掉回退箱 1394 天导致永不刷新）。

### `检测到 Syscall 接口调用时延异常（侧信道）`（现场 1.5442）

Maple 3.0.0 的判据是双侧 `[0.50, 1.50]`，现场 1.5442 越界。该探针（raw208 setsockopt /
raw41 pivot_root）不是宿主插桩造成的（内核不 hook 这两个 syscall，全局 tracepoint 只会把
比值推向 1），差异来自两组采样之间的 CPU 频率爬升。31456 只对**应用 uid 的 pivot_root**
加约 200ns 确定性等量开销（应用几乎不会正常调用 pivot_root），把探针的 pivot 组拉长、
比值回到带内；不碰时钟/调度/setsockopt 热路径。

### 验证

- 本地：keybox 8 场景模拟全过（含 12-02 到期换箱、吊销、用户箱保护、死池 off）；
  `bash -n` 三脚本通过；版本/许可证/UAPI/包名等 CI guard 全过；管理器 `assembleRelease` 通过。
- CI 与真机：本轮网络受限（校园网认证）与无真机，发布与真机复测留待网络恢复后完成。

---

## v31455 · 2026-11-29 · 引导事务误回滚修复 / Maple 3.0.0 适配 / 主题商店 1:1 / 新图标

> 类型：故障修复 + 检测对抗适配 + 管理器 UI/资源更新（无 UAPI 变更）

### 刷完新内核、重启却回到原厂/上一个内核（核心修复）

真机反馈「有时候重启我们的内核会变成原厂内核或上一次刷入的内核」，根因在 fail-closed 引导事务
（`userspace/ksud/src/boot_txn.rs`）的判定过粗，共三条触发路径：

1. **刷写后又有别的写入**：AnyKernel3 / fastboot / TWRP / 第二次直接安装都会改分区内容，
   旧实现把「分区哈希 ≠ 刷写哈希」一律当成「我们的写入没生效」，重启时把 prepare 备份写回去，
   覆盖掉刚刷进去的新内核。现在刷写成功后回读分区并写 `.flashed` 标记；有标记再出现内容不符，
   只可能是之后又被刷过，直接撤销事务、绝不写回分区。
2. **force 重刷把回滚基线前移**：第二次直接安装会把「刚写进去、从未启动过」的镜像当成新的
   回滚基线，之后回滚落到一个没验证过的内核 —— 用户看到「回到上一次刷进去的内核」。
   现在 force 复用上一笔事务里仍然完整的那份刷写前备份，只给没覆盖到的分区重新备份。
3. **Observed 阶段不看分区内容**：连续错过 commit 就回滚，事务还会跨过后续刷写存活到下次开机。
   现在 Observed 会核对分区里是否仍是当初验证过的镜像：被后续刷写替换就撤销事务；
   A/B 槽位回退则只还原被刷的那个槽。

同时：还原只写**目标分区**（不再把 boot/init_boot 一起写回）、commit 条件放宽（`zygote*` /
`system_server` comm 前缀、OTA `bootctl mark-boot-successful` 失败只警告仍清事务）、损坏的状态
文件隔离后继续开机、AK3 刷写成功后清掉可能残留的直接安装事务。决策逻辑抽成纯函数
（`boot_txn_decide.rs`）并有 15 个 host 单测；Android `cargo ndk check` / clippy / rustfmt 全过。
**本轮无真机，刷机恢复未在硬件上验证。**

### Maple 检测 3.0.0（vc77）适配

- 移除管理器 `XecBootReceiver` 上残留的 `me.weishu.kernelsu.magica.LAUNCH` 动作声明：
  它是 Maple 3.0.0 `root_manager_identity` 已知动作表里的一项，仓库内也没有发送方
  （开机恢复由 `USER_UNLOCKED` + `StealthRecoveryReceiver` 覆盖）。
- `sys_enter` 重定向降开销：sucompat 的 `newfstatat`/`statx`/`faccessat` 钩子本来只对
  allowlist 内 uid 生效，现在在重定向前先做同一个 allowlist 判断，普通应用（含检测工具）
  不再为每次 stat 访问支付 dispatcher 开销。
- `syscall_timing`（无效系统调用 208/41 时延）：3.0.0 的判据从单向 `>1.20` 改成双侧
  `[0.50,1.50]`；历史上 1.3111（未 root）/1.4804（已 root）都落在带内。结论是**与我们的
  内核无关**（两个 syscall 都没有被 hook/重定向，全局 tracepoint 只会把比值推向 1），
  未改任何内核时序路径。
- `root_ksu_syscall_timing`（newfstatat/statx 对时延）：结论是该判据在正常内核上结构性
  无法触发（第二组 faccessat/openat 比值不可能 >1.2），不为此冒险改 SUSFS 钩子。
- 已知未解项：`drm_level`/`drm_unique_id`（Widevine ↔ Key Attestation 交叉验证，属于 TEE
  引擎正确性）、`kernelsu_traits` 的 SELinux 策略类型/授权信号（需要 native 策略解码器）、
  `selinux_integrity`/`selinux_chunqiu` 的新视图一致性（需真机确认）。**本轮无真机，未验证。**

### Keybox 到期自动换箱

内置 Yurikey 箱子叶子 2026-12-01 到期、上游尚未换箱（最后提交 2026-11-22）。随包 keybox 改为
「当期箱 + 长期回退箱」的池：开机/巡检先选箱再算路由，主箱将过期时自动切到回退箱；
支持从自有国内镜像（`42.193.123.248`）刷新，校验链/有效期/私钥匹配/Google 根，并按
Maple 3.0.0 随包的吊销序列号名单（`keybox-denylist.txt`）拒绝已撤销箱子。发布门禁改为
「池里至少一份当前可用箱」，主箱剩余天数不足时只告警不再误拦发布。

### 主题商店 / 图标 / README

- 主题商店按 HyperOS 主题商店重做：顶栏搜索胶囊 + 底部四栏、推荐页轮播/金刚区/横排货架/
  Top3 榜单/双列网格、分类与排行、详情页满宽大图与固定 CTA、搜索页、我的页（当前主题/
  已安装/下载/收藏）。只用真实索引数据，不造价格/运营位，功能动作全部走原有 `StoreActions`。
- 管理器图标换成新的 XEC Kernel Ultra Logo：自适应图标（前景/渐变底/单色）+ 全部密度
  legacy 方形/圆形 PNG + 启动图，About 页/启动页同步。
- README / README_ZH 重写：徽章、Why XEC 表格、KMI/LKM 矩阵、真实截图、四种安装路线、
  下载/构建、检测与 Play Integrity 边界、许可证与三方声明。

### 验证边界

- 本地：`assembleRelease`（签名、versionCode 31455）通过；`cargo ndk check` / clippy /
  boot 决策单测 15/15；9 个 CI guard 脚本全过；`bash -n`、XML/JSON、diff-check 通过。
- CI：本次发布构建见 release 页（body 按惯例为空）。
- **真机：本轮用户确认不做真机验证**；刷机恢复、主题商店观感、Maple 3.0.0 实机扫描结果
  留待下一轮真机确认。

---

## 未发布 · 质变批（六方向）+ APatch 式超级密钥

> 类型：内核 UAPI 扩展 + 管理器能力扩展（新增 ioctl 110–116，全部在本树扩展号段，上游命令号与语义不动）

### 新增

- **受限 Root（④，ioctl 110/111）**：白名单 uid 只能 `su -c <命令>` 取 root（basename/全路径匹配）；GRANT_ROOT 与交互式 su 一律拒绝，fail closed。白名单只存内核 RAM，管理器持久层开机重放。
- **超级密钥（ioctl 112/113/114，feature 7）**：APatch 式守卫——内核只存 SHA-256（自含 FIPS 180-4 实现），掉电即失；守卫武装期间 SET_APP_PROFILE / SET_SEPOLICY / SET_FEATURE / SET_EXEC_POLICY / SET_UTS_SPOOF 需先经 SUPERKEY_AUTH 认证的 driver fd；GRANT_ROOT 故意不拦（allow list 已管 su，加密钥位会毁掉标准 su 客户端）。密钥本体经 AndroidKeystore AES/GCM 加密落盘。
- **Per-app Uname 身份（⑥，ioctl 115/116）**：按 uid 改写 uname(2) 的 release/version——真 syscall 成功后只改写用户缓冲，内核 uts 状态不动（init 等内核侧消费者不受影响）。空串保留真实字段；条目存内核 RAM + 管理器持久层重放；仅覆盖 64 位进程（syscall dispatcher 跳过 compat，这是现有钩子基建的边界）。
- **Profile 离线生成器（②）**：提权页一键「同 KMI 近邻生成」——精确匹配缺失时，克隆同 androidXX-kmi 代、patch 版本最近的已发布 profile 并重绑本机 release。**诚实边界**：偏移是同 KMI 近邻的继承值而非本机实测（GKI KMI 稳定契约使其大概率正确）；派生头注释写明来源与风险；近邻也没有时退 major.minor 模板（全 null，运行时 fail closed 拒绝执行直到人工填完）。
- **内置 KPM 装载（③）**：`kpm_samples/susfs_lite` 由 CI（build-xecpro.yml）编进 APK assets/kpm/，KPM 页一键装载（与手动刷 .kpm 同一条 `xudc kpm load` 通路，boot 自动重载；默认参数 = 管理器 uid 可见 + 隐藏 /data/adb、/debug_ramdisk）。样例保持实验定位：只覆盖 stat 族 + faccessat，getdents64 不隐藏；`xudc kpm unload susfs_lite` 可完整撤掉。（已于 2026-11-04 的 D4 中整体移除）
- **自动重放引擎（⑦）**：开机 BOOT_COMPLETED 无头重跑 GhostLock（BL 锁定设备的“准永久”root）——通知栏进度、失败重试上限、OTA 后 profile 失效不硬跑。
- **BL 解锁情报（⑧）**：三 prop 交叉检测本机锁定状态（未知按锁定）+ 机型×官方解锁通道×代价表；只陈述事实，锁着就明说“写 boot 会变砖”，不假承诺强制解锁。
- **隐身入口（寄生管理器）**：管理器图标可从桌面隐藏；入口寄生在系统设置「激活开发者选项」的原生手势上——设置 → 关于手机 → 连点版本号 **10 下**拉起管理器（连点 5 下解锁开发者选项的原生行为完全不受影响）。实现 = xudc 新增 stealth 守卫（root 侧读 /dev/input 触摸流，只在「前台焦点在系统设置 + 时间窗内连点达标」时触发并 am start；连点 5 下的原生逻辑无感知）。开机自启挂在 on_boot_completed；配置 /data/adb/ksu/stealth.conf，删配置守卫自退。**开启顺序是安全关键：守卫武装成功才藏图标**；永久兜底 = adb shell am start（确认对话框里给出完整命令）。
  - **v2 修复（真机实测教训）**：launcher 组件是品牌壳 XecMainActivity（MainActivity 子类）且停用组件无法被 am start——v1 停错了组件、守卫指向死组件。v2：守卫落点改为常开 StealthLaunchActivity（无 LAUNCHER filter 永不停用、exported）；图标组件运行时发现并存 prefs（隐身后 query 查不到，恢复靠 prefs）；管理器每次启动自愈恢复基础 MainActivity（修复 v1 留下的坏状态）。
- **一键永久（①，BL 闸门）**：仅 BL 已解锁设备显示；GKI 走 installBoot 强制备份、<5.10 走 dd 导出，写回前后 sha256 对账，备份落 /data/adb/xec。

### 「一个 .ko 通吃全部内核」的诚实结论（②）

做不到，且不要相信声称能做到的工具。技术账：本树 `kernel/infra/symbol_resolver.c` 已经把**符号层**做成运行时 kallsyms 解析（符号名不再编译期绑定），但**结构布局**（task_struct/cred 等的字段偏移、percpu 布局）是各内核编译期固化的，ELF 重定位只能对上编它时的那个布局。GKI 的 KMI 稳定契约正是为此存在：同 KMI 代内布局冻结，所以按 KMI 分发 .ko（本树现状，8 个 KMI 各一）是可达的最细粒度；跨 KMI/非 GKI 内核没有通用 .ko。GhostLock 那类“运行时探测偏移”路线（提权 profile 里那堆 task_struct 偏移）就是绕开这个限制的另一种代价。

### 验证

- 内核：stub 类型检查 + 工作流 `bash -n`（本地无 Android 工具链，clang/NDK 编译在 CI）；CI 三轮错误（jni.cc 孤儿前缀、exec_policy fortify、superkey 头文件与 feature 签名、jni 窄化、宏前置）已全修。
- 管理器：`check_kt_all.py`（char-literal 感知配平 v2）全量过；新增字符串双语齐。
- 真机验证未做（等用户开口）。

---

## v31148 · 2026-10-24 · Liquid Home：XEC Score、外观编辑器、分享卡、小组件与磁贴

> 类型：管理器 UI / 交互更新（不改 supercall、allowlist、内核 ABI）

### 新增

- **XEC Score**：9 项本地检查——Root、SELinux、SUSFS、TEE 注入、守护组件、LKM、UAPI、稳定版、运行模式；0–100 分，S/A/B/C/D 评级，每项在卡片上可解释。
- **动态 Hero**：评分环、呼吸光晕、扫描线、守护天数；评级颜色随分数变化。
- **首页状态卡外观编辑器**：右上角 Palette 入口，选图、预览、模糊（0–24 dp）、压暗（0–65%）、恢复默认；图片仍走 `ModuleBackgrounds` 私有存储，不新增权限。
- **分享设备卡**：Canvas 生成 1080×1440 PNG，带评分、设备、内核、SUSFS 与检查项；FileProvider + 系统分享，本地生成不上传。
- **桌面小组件 `XEC Score`**：显示分数/评级/状态，点击打开管理器，按钮进入现有 OneTapHide 流程。
- **快捷设置磁贴 `XEC Hide`**：显示上次健康状态；点击打开 OneTapHide（安全模式会拦截）。
- **首页入场动效**：Hero 与状态卡错峰淡入/上滑；保留 Splash 与 Liquid Glass 采样链。

### 安全/一致性

- 磁贴/小组件的“一键隐藏”使用与模块深链相同的 `SettingsRepository.intentToken`，不是导出的无名 Activity action。
- TEE 评分使用 `keystore2` 的 `/proc/<pid>/maps` 是否真的映射 `libTEESimulator`，不把“进程活着”误判成注入成功。
- 外观图片只写入应用私有目录；分享卡只写 `cacheDir` 并在生成后保留最近 3 张。

### 验证

- `:app:compileDebugKotlin`、`:app:assembleDebug` 通过（JDK 21 / compileSdk 37.0 / NDK 29）。
- 本机调试包约 49 MB，放在 `manager/app/build/outputs/apk/debug/`；本地冒烟使用了 v31147 release 的 `xudc` 作为 `libxeccli.so`，正式构建由 CI 从当前 `userspace/ksud` 源码生成。
- lint 的缺翻译项是仓库既有问题；本次新增的 XEC 字符串已做局部 `MissingTranslation` 抑制，widget RemoteView / TileService 的新增错误已修掉。
- 尚未发布。

---

## v31141 · 2026-10-17 · 上游同步（67 提交）+ TEE 注入链修复；内置 TA/TEE 回到 v31121 的默认行为

> 类型：上游同步 + 事故修复 + 行为回退（用户裁决：v31121 那版最正常）

**这一版实际是什么样**（一句话版）：

- **上游 `tiann/KernelSU` 的 67 个提交**（`dfadc08334..0faec0cc7b`）已合进来：kernel 拿到
  module preinit（含 nolibc runner）、原生 module_blacklist、shell_su_adb_only、ksu_config
  特征强制、SELinux/avtab/sidtab 与 pkg_observer/throne_tracker 的一系列修复、riscv64 LKM；
  ksud 拿到热安装、preinit 钩子、boot 阶段超时、waitsys/软重启修复、坏 zip 与模块配置校验、
  kallsyms token、resetprop ro 长值等。**管理器仍是我们自己的版本**（上游 manager 特性
  与我们的主题/Miuix 重写正面冲突，留作独立一轮）。
- **内置 TA/TEE 的行为回到 v31121**：默认开启并开机内置运行（缺开关文件即视为开启），
  开机环境伪装（属性 + cmdline 回锁）也默认开启；**撤掉**上一版「按需下载并刷入」的入口。
- **但保留注入链修复**：运行期开引擎会重打 keystore 侧 sepolicy、`ksud builtin repair`
  与「修复引擎」按钮、注入/启动/策略三行诊断 —— 没有这些，v31128 之后那套开关下的引擎
  根本起不来（这正是当时"内置模块无法启动"的根因）。
- 两个模块 zip 仍随 Release 发布（`XECKernel Ultra-TEE-module.zip` / `-TA-module.zip`），
  想当普通模块用的人可以自己刷；管理器不再推这条路。


> 类型：行为变更 + 降指纹（对外可见：检测页出现「按需安装」，属性伪装默认不再生效）

### 现象与判断

用户实测：**打游戏时多次弹「环境异常」，而刷原版 KernelSU 不会**。两者唯一的差异就是
这套内置链路 —— ksud 每次开机都会把 TA/TEE 解密到 tmpfs、直接拉起引擎、外加一堆看护
循环，于是**不装任何模块的设备上照样有一条完整的引擎链**（注入 keystore2、伪造证明、
tmpfs 运行目录、keystore 侧 sepolicy 规则），再叠加"开机把 ro.boot.* 与 cmdline 改成
已回锁视图"。对完整性检测来说，这本身就是可读的环境指纹；而且**只改属性、密钥证明却
还是真实 TEE 时两边互相矛盾**（属性说已回锁、证明说 deviceLocked=false）——矛盾比诚实
的解锁态更容易被判成异常。

### 改了什么

- **内置 TA/TEE 默认不再运行**：开关文件缺失即视为关闭，只有显式 `1/on/yes` 才跑；
  关掉时 ksud 不解密、不执行任何阶段脚本、不加载 keystore 侧策略，设备上零痕迹。
- **用户自己刷进来的模块不受该开关约束**（模块目录在 `/data/adb/modules/` 下即为外部形态）：
  刷了就是要它跑 —— 两种形态互不干扰，内置那份检测到外部模块在位时照旧让位。
- **改为外部分发 + 一键刷入**：CI 在 `ksud.yml` 里把两棵模块树打成**普通模块 zip**
  （`XECKernel Ultra-TEE-module.zip` / `XECKernel Ultra-TA-module.zip`），随 Release 发布并镜像到
  自建网盘 `/modules/`；检测页新增「按需安装（推荐）」区，两个按钮 → 下载 → 交给 ksud 安装
  → 重启生效。装完之后它就是一个**普通模块**：模块列表里看得见、能停用、能卸载。
- **开机环境伪装改成用户开关、默认关闭**：`ksud builtin spoof on|off` + 检测页第三个开关。
  关闭时没有任何属性改写、不叠加 cmdline、不加 SELinux deny，环境与原版 KernelSU 完全一致；
  打开时给出明确提示（没有 TEE 引擎接管证明的话，两边会矛盾，更容易被判异常）。
- 上一批的注入诊断（`keystore 注入` / `启动诊断` / `策略状态` / 「修复引擎」）全部保留：
  装了外部模块的人照样能一眼看出注入有没有成功。

### 待验证

- 真机确认：默认状态下游戏不再弹「环境异常」；装上外部 TEE 模块后注入与验机结果正常；
  两个开关切换后重启仍然生效。

### 追加裁决（2026-10-16）：回到 v31121 的行为

用户实测 **v31121 那版最正常**，要求只回退**内置 TA/TEE 的行为**，其余（上游同步 67 提交、
注入链修复、诊断）全部保留：

- 内置 TA/TEE **默认开启并开机内置运行**（缺开关文件 / 缺键即视为开启），只有明确的
  `0/false/off/no` 才算关闭 —— 即 v31121 的状态；
- **开机环境伪装（属性 + cmdline 回锁）默认开启**，检测页第三个开关可以关掉；
- **撤掉「按需下载并刷入」**那套外部安装入口（模块 zip 仍随 Release 发布，想当普通模块用的人
  可以自己刷，但管理器不再推这条路）；
- 保留：运行期重打 keystore 侧 sepolicy、`ksud builtin repair`、「修复引擎」按钮、
  注入/启动/策略三行诊断 —— 没有这些，引擎在 31128 之后那套开关下根本起不来。


---

### 附：TEE 注入链修复（本版已包含）

> 类型：事故修复（用户实测："开关打不开内置模块，检测页还是老样子"）

### 根因：换了"用户可选"之后，注入链缺了一环

引擎的拦截靠**注入**，不是靠"进程在跑"：守护进程（`app_process` 跑的 Kotlin/JVM 进程）
用 `exec ./inject $(pidof keystore2) libTEESimulator.so entry` ptrace 进 keystore2，让
keystore2 `dlopen` + mmap `/data/adb/tricky_store/libTEESimulator.so`，由那个库在
keystore2 里装 binder hook。`supervisor` 只是个 fork/重启壳子（5 行 C 代码），不碰 keystore2。

这一链有两处前提以前没人管：

1. **keystore2 必须能读/mmap 那个 .so** —— 靠模块 `sepolicy.rule` 里的
   `allow keystore {adb_data_file shell_data_file tmpfs} file *`。这几条以前**只在开机
   post-fs-data 加载一次**；v31128 把内置模块改成"用户可选、默认关闭"之后，用户在检测页
   打开开关走的是 `ksud builtin enable tee`：它解密、启动 `service.sh`，**却没人再补这几条
   规则**。keystore2 打不开 .so → 注入失败 → 守护进程重试 5 次后 `exitProcess(1)` →
   supervisor 500ms 后拉起 → 再失败……设备上就是"内置模块怎么都起不来"，日志里只有一行
   `Failed to find backdoor after 5 retries`。
2. **没有任何界面能看出"注入没成功"** —— 以前只看 `pidof keymint_svc`：采样点撞上就报
   "运行中"，撞不上就报"引擎没跑"，两种都不说明原因，而且"进程在跑但没注入"这种**零拦截**
   状态会被显示成一切正常。

### 修复

- **`ksud builtin enable tee` 现在会重打该模块的 `sepolicy.rule`**（`apply_builtin_sepolicy`），
  并在解密前先清空运行目录 —— 后者修掉"materialize 不覆盖已存在文件"导致的老文件残留。
- 新增 **`ksud builtin repair <tee|ta>`**：重打 sepolicy + 重新解密一份干净的运行目录 +
  收掉正在反复重启的旧引擎 + 以 `service.sh --repair` 干净重启（脚本会核对注入状态，
  必要时**换一个干净的 keystore2 进程**再注入）。检测页与 TEE 看板各有一个「修复引擎」按钮。
- 引擎资产完整性变成**硬错误**：`store_builtin_blob` 先检查 `classes.dex` /
  `libTEESimulator.so` / `libcertgen.so` / `inject` / `supervisor` / `daemon` / `sepolicy.rule`
  等是否真的被打进这一版 ksud（它们不在 git 里，由 CI 的 `build-builtin-modules.sh` 生成；
  任何一次"没跑那个脚本就编译"都会得到一个"能跑但引擎永远起不来"的 ksud），
  `ksud builtin status` 里也会带 `assets=` / `runtimeassets=`。
- **注入状态成为一等事实**：设备侧自检与看板都会检查
  `/proc/$(pidof keystore2)/maps` 里有没有 `libTEESimulator` —— 这是"到底拦不拦得住"的
  唯一硬证据；自检新增 `not_injected` 结论，并在发现"引擎在跑但没注入 / 守护进程反复重启"
  时**自动重启整条注入链**（每次开机限额，必要时换 keystore2）。
- **启动诊断落到文件**：`service.sh` 把"走到哪一步、结果如何"写进
  `/data/adb/.xudc_secure/engine-start.txt`（TA 侧是 `ta-start.txt`），开机 / 手动 / 修复
  三种模式都写；看板与开关卡片直接显示。以前脚本里十几处 `|| exit 1` 一退出就什么都不写。

### 管理器侧：开关不再依赖设备上那份 ksud
- 检测页的开关改走**管理器自带**的 ksud（APK 里的 `libxeccli.so`）。设备侧那份是内核带着
  装的，只更新管理器时它可能还是旧的（不认 `builtin` 子命令），于是"开关点了没反应"。
- 同时探明**内核侧那份** ksud 是否支持开关：不支持就明确写出"本次开关只在当前这次开机内
  有效，重启后会失效，请一并更新内核 / LKM"。
- 挂载态（<5.10 Magisk 路线）本来就跑不了内置模块，卡片直接说明并让用户改用 Magisk 模块。
- 四种失败不再塌成同一句话：命令失败 / 资产缺失 / 运行目录不完整 / 注入失败，
  各自的文案与出路分开；开关动作改为**重读状态核对**（以前 `disable` 对已关掉的模块也返回
  成功，会弹出一句"已关闭"却什么都没发生）。

### 默认值改回"开"（只有明确关闭才算关）

- v31128 把"开关文件缺失"当成**关闭**，于是**全新安装、或者只更新了内核没装新管理器的设备上
  什么都没在拦** —— 用户 2026-10-16 报的"TEE 还是有问题"里就有这一条。
- 现在 ksud（`builtin_flags`）、两个模块脚本（`builtin_flag_on`）、管理器（`teeon`）
  **同一口径：缺文件 / 缺键 = 开启**，只有明确的 `0/false/off/no` 才算关闭；
  解析不出来的值保持开启（"少拦一次"的代价比"用户以为开着、其实什么都没拦"小得多）。
- "两个模块不打架"依旧由让位逻辑（外部模块在位就 stand down）与"绝不删用户模块目录"保证，
  不靠默认关闭实现；用户随时可以在检测页把它们关掉。


---

## v31128 · 2026-10-16 · 内置 TA / TEE 改为用户可选，并修掉「刷入的模块重启后从列表里消失」

> 类型：行为变更（内置 TA/TEE **默认关闭**，开关在「检测」页）+ 事故修复

### 事故：自己刷的 TA / TrickyStore 模块，重启后从管理器的模块列表里消失

用户实测报告：刷入 TA 与 TEE 模块、重启之后，那两个模块在管理器的模块列表里没有了。
根因是内置模块脚本里三条**无差别**的删除/标记路径，受害者都是用户自己装的那一份：

- `tricky_store/service.sh` 的兼容目录清理是无条件 `rm -rf /data/adb/modules/tricky_store`。
  那个兼容目录（只放一个 `libcertgen.so`、没有 `module.prop`）是本项目以前造的，但
  **用户自己刷的上游 TrickyStore 用的正是同一个目录名** —— 一次自动接管（外部模块占位
  但引擎没起来时的 `--takeover`）之后，用户的模块目录就被删掉了。
  现在只删**能证明是我们那个壳**的目录（没有 `module.prop`，且除 `libcertgen.so` 外没有
  别的东西）；带 `module.prop` 的一律保持原样并写日志。
- `TA_enhanced/post-fs-data.sh` 在找不到 TrickyStore 时会 `rm -rf /data/adb/modules/
  TA_enhanced` 再建一个带 `remove` 的目录，或者 `touch "$MODPATH/remove"`（上游的
  "自毁"逻辑）。模块被标上 `remove` 之后下一次开机就被 ksud 清掉，列表里也就没了。
  现在只记日志，不删、不标记。
- `TA_enhanced/service.sh` 的「Magisk Module Hiding」只看 `action.sh` 在不在，而
  KernelSU / APatch 的模块同样有 `action.sh`：在内核态设备上它会把自己拷成
  `/data/adb/modules/.TA_enhanced`，然后删掉可见目录 `/data/adb/modules/TA_enhanced`。
  现在隐藏只在 `MANAGER=MAGISK` **且**脚本确实从 `/data/adb/modules/` 下执行时才做。

同时修掉一个会让上面的删除被触发的误判：让位/接管的存活判据原来只认本项目引擎的新
进程名 `keymint_svc`，而**用户装的上游 TEESimulator / TrickyStore 的引擎进程叫
`TEESimulator`** —— 于是"外部引擎活得好好的"被判成"外部模块占位但零拦截"，内置那份
自动 `--takeover` 起第二个引擎（两套 grant ledger、两套证书缓存互相打架）。现在存活
判据同时认两个名字，外部模块识别也扩到"目录里带 `classes.dex` + `libTEESimulator.so`
的任何已启用模块"与 `module.prop` 里的 id，改名/换目录名都能认出来。

### 内置 TA / TEE 改为用户可选（两个互相独立的开关）

- 位置在**检测页**第二张卡「内置模块（用户可选）」，两个开关各自独立：开 TEE 不会顺带
  开 TA，关 TA 也不动 TEE。默认**都是关闭**：内置能力不再默认接管设备。
- 开关落在 `/data/adb/.xudc_secure/builtin.conf`（一行一个 `key=1|0`），三处共用同一份：
  ksud 开机时决定要不要解密/执行、模块脚本运行期复查、管理器渲染开关。
- 新增 `ksud builtin status|enable|disable <tee|ta>`：`status` 输出 JSON（开关、运行目录、
  外部模块），`enable/disable` 写完开关**立刻**生效——enable 现场解密 + 起引擎，
  disable 走模块自己的 `--stop`（收进程、重启一次 keystore2 丢掉已注入的引擎代码、
  自检结论写成 `verdict=disabled`），然后把运行目录删掉。
- 关掉的内置模块在设备上不留痕迹：不解密进 `/dev/.xudc_hidden`、不执行任何阶段脚本、
  不贡献 sepolicy/system.prop/init rc，看护循环（自检、keybox 守护、回锁守护、15s 对账）
  在下一次 tick 自行退出。挂载态（Magisk 路线）没有内置模块，卡片会说明"这一项不适用"。

### TEE 看板：分得清「关掉了」和「没跑」

- 设备侧自检新增 `verdict=disabled`；看板的引擎、根证书、拦截名单、引擎文件、补丁失败
  各行在内置 TEE 关闭时不再标红（那读到的是上一轮留下的状态），并给出「内置 TEE 已被
  你关闭」的归属行与一句说明，而不是继续报"引擎未运行"的故障文案。
- 「接管引擎」按钮的判据改成"没有任何引擎在跑、且用户没关掉内置 TEE"；按钮会先把开关
  打开再 `--takeover` —— 开关文件是唯一权威。

### 中文化

- 把 9 个**只写在英文里**的字符串补上中文并清空 `check_strings_parity.py` 的历史豁免
  白名单（此后任何新 key 只写英文都会直接失败）：`App Profile`（应用配置）、
  `ADB Root`（ADB Root 权限）、SU 日志的四类事件名（Root 执行 / 经典 su / 授予 root /
  守护进程重启）、模块 WebUI 终端的三句（正在启动模块 Web 服务…等）。
- 检测页新增的开关卡片全部走中文资源，`TA_enhanced` / `tricky_store` 这类内部 id 不再
  出现在界面上。

### 守卫

- 新增 `_scratch/check_builtin_modules.py`：钉死"内置模块必须按开关运行、且任何脚本都
  不许无条件删 `/data/adb/modules/<id>`"（含 ksud 侧闸门、CLI 子命令、两个模块的
  `--stop`、看护循环闸门、管理器卡片与中英字符串）。
- `check_tee_contract.py` 放行两类**探测**目标（上游 `TEESimulator`、`keystore2`），
  本模块自己的身份仍然只允许 `keymint_svc` 一个名字。

### 待验证

- 以上都是静态契约与本地守卫的结论：真机仍需确认「关闭后 keystore2 重启能恢复真实
  证明」「开启后引擎能在运行期接管」「两个开关切换后重启仍然生效」。

---

## v31121 · 2026-10-15 · 主题系统与主题商城 + TEE 开机自检/去指纹

> 类型：新增功能（对外可见：设置页多一个「主题」入口，整个界面的配色/圆角/玻璃/背景都能换）

### 新增：整套换肤（配色 + 圆角 + 玻璃 + 背景）

- 设计令牌层多了一个**主题入口**：`XcTheme` 现在可以接收一套 `XcThemeData`，一次换掉颜色、
  形状、玻璃三组令牌 —— 全 App 42 个文件、237 处 `Xc.colors.*` 一行都不用改，切主题时整棵树
  重组一次即可（这正是当初把令牌做成 `CompositionLocal` 的用意）。
- 玻璃第一次变成可调：新增 `XcGlass`（模糊半径/折射/覆色浓度/亮边/高光/暗部/光泽，**全是倍率**，
  默认 1.0 = 今天的样子），玻璃壳层与透明玻璃各自读它。主题只在这个基础上做整体加减，
  不写死绝对值 —— 否则任何组合下都得重新论证文字可读性。
- 模块页那套霓虹板（`XcNeon`）保持它"不外溢"的约定：主题**不写就不动它**，写了才覆盖。
- 背景图沿用现成的壁纸链路（根层壁纸就是全 App 玻璃的折射源）：主题带图时写进
  `WallpaperStore` 并落 `wallpaper_light/dark`；槽位前缀带主题 id，所以**不会删掉用户自己选的背景**，
  「恢复默认外观」也会把用户原来那张还回去。

### 新增：主题商城

- 默认源是自建主题仓库 `byBOOK10086/XECKernelPro-Themes`（jsDelivr → GitHub raw 两级回退，
  与模块仓库同一套口径），索引里的每个包都带 `sha256`，下载后校验、不匹配当场丢弃。
- 卡片直接给出缩略色块（索引里带 `accent`/深浅两档底色）、作者、版本、体积，以及
  「下载 / 应用 / 可更新 / 已安装」四种状态；下载走私有目录 + 进度回调，不落公共 Downloads。
- 主题包走 `RemoteDownloader`（一次自动重试 + zip 头校验），装进 `filesDir/themes/<id>/`。

### 新增：主题编辑器

- 基于**当前外观**改：深/浅两档各 15 个颜色令牌逐项可改（点色块出取色器：预设色 + 手填
  `#RGB/#RRGGBB/#AARRGGBB`）、圆角 7 档、玻璃 7 个倍率、背景图两张（相册选图）、
  模块页霓虹板 25 个槽位（可选）。
- 只把**改过的**令牌写进包：未改的沿用内置默认，于是同一份主题在旧版管理器上也能装
  （未知键忽略、缺失键取默认）。
- 元数据（名称/ID/作者/版本/一句话简介/详细说明）跟着包走；ID 有正则校验，重名会提示覆盖。

### 新增：自己发布，别人下载

- 「导出主题包」走系统文件选择器存 `.xectheme`（清单里没有任何存储权限，写公共目录会直接失败）；
- 「发布到主题商城」把包传到 XEC 网盘（与远程模块助手同一条 OpenList 通道，**不需要 GitHub 账号**
  就能拿到直链），随后弹出提交表单入口 —— 在主题仓库开一个 issue，机器人校验（zip 结构、
  体积/条目上限、禁止可执行条目、路径穿越、id/版本必填）通过后收进索引、重建 `themes.json`
  并回帖，管理器刷新即可看到。
- 主题仓库同时带上 `sources.json`（作者自己托管直链）与示例主题，方便别人照着做。

### 其它

- 守卫新增 `_scratch/check_theme_contract.py`（92 条）：把主题包格式（App 与仓库脚本的上限、
  id 正则、禁止条目）、索引字段、令牌注入点、换肤链路（应用/恢复/不误删用户背景）钉在一起；
  `check_kt_imports.py` 与括号/编码扫描也扩到 `data/theme`、`ui/design`（原先只扫 `ui/screen`）。
- `WallpaperStore` 多两个入口：从本地文件导入背景、按槽位清理（主题专用）。
- `Downloader.kt` 多一个 `sha256Of(file)`（主题包是文件、不是 content Uri）。

### 内部调试后的三条修复（用户实测反馈）

- **商城下载不再吊死在 jsDelivr 单点上**：索引里的包地址原本只有一个域名，CDN 一抽风就彻底装不上。
  现在会在 `cdn/fastly/gcore.jsdelivr.net` 与 `raw.githubusercontent.com` 之间互推候选逐个重试；
  **sha256 不匹配也会换下一个镜像**（不同边缘节点缓存不同步时正是这么救回来的），全部候选都失败才丢弃。
- **自定义主题源不再被偷偷顶替**：原先即使用户自己填了源，失败后仍会回退到官方索引；现在只有用内置源时
  才追加官方 raw 兜底，自定义源只走它自己推导出的镜像。
- **异常退出留下的半包不再冒充主题**：本地主题目录里点开头的 `.staging-*` 一律跳过（只跳过不删，
  避免与正在进行的安装抢目录）。

### 发布路径重做：真·一键上传，不需要 GitHub 账号

- 入口长在了正确的地方：**商城页顶部新增「发布我的主题」**（此前入口只藏在「我的主题」的卡片按钮里，
  用户反馈的原话就是"主题商店无法上传"——因为根本没找到）。点开是「选择要发布的主题」列表。
- 包传到网盘 `/uploads/pending/` 后，主题仓库的定时任务每 10 分钟扫一次，按**内容 sha256 去重**后
  自动收进索引——**不需要打开 github.com、不需要 GitHub 账号**（国内手机上那一步常年打不开，
  这正是"上传了但商城一直不出现"的主因）。开 issue 提交那条路仍然保留（想留言/要回执时用），
  两条路走的是**同一份收货代码**。
- 每类上传（含被拒的）记在 `pending-seen.json` 里，避免每轮重复下载；被拒的包不会进仓库。

### 新增：首页每张卡片可以各设背景

- 主题包新增 `blocks` 段：给首页六张卡片（状态卡 / 更新卡 / 警告卡 / 提权入口 / 支持链接 / 信息卡）
  各自设**颜色或图片 + 不透明度 + 压暗**，还能只对深色或浅色档生效。
- 编辑器新增「区块背景」区，逐张卡一行：色块取色器、选图/清图、透明度与压暗调步、明暗档三选一、重置。
- 认不出的区块 id / 字段一律安静忽略：新版主题在旧版管理器上照样能装，只是少一块背景。

### TEE（密钥证明）开机自检与自愈

- 引擎侧新增 `tee_selfcheck`：开机 75 秒、看护循环、以及每 2 分钟各核对一遍
  **引擎进程 / keybox 链末是不是有效的 Google 根 / 验机工具在不在拦截名单 / 锁态属性有没有漂移**，
  能自己修的当场修（每类每次开机限额，不会反复重启或刷日志），结论写进
  `/data/adb/.xudc_secure/tee-selfcheck.txt`。
- 管理器「检测 → TEE 引擎与拦截」顶部直接显示这句结论（已接管 / 引擎没在跑 / 箱子不可用 /
  名单缺项 / 属性漂移），并新增「自检并修复」按钮（按一个触发文件，让设备侧跑，管理器不自己重算）。
- **"是 Google 根但已过期"成为独立状态**：2026-05-25 那代第一代硬件根到期后，链末指纹仍然"像 Google"、
  证书却已过期，检测方照样报「证书链不受信任」；现在过期的箱子会被内置的有效副本顶掉。

### TEE 去指纹（减少"被认出来"的廉价特征）

- 引擎进程名与 logcat tag 从 `TEESimulator` 换成中性名（唯一真源在 `daemon` 的 `--nice-name`，改名不漏处）；
- **不再创建** `/data/adb/modules/tricky_store` 兼容目录（并清理历史遗留）——它此前只是为了迁就 DEX 里
  写死的证书生成库路径，现已改为从引擎运行目录加载；
- 引擎日志从 `/data/adb/tricky_store/.engine.log` 迁到 `/data/adb/.xudc_secure/engine.log`（含内容迁移）。

### 说明：内置验机工具那条「检测到TrickyStore或类似模块」

- 这行红字来自**管理器内置的验机工具本身**（`wu.keyChain.test`），不是 keybox 的问题：它把自己签的
  一张证书写进系统密钥库再读回来比对，只要引擎覆盖它（我们在名单里保留了它）这条就必然出现。
  它**没有**任何 keybox 黑名单（链末那张根它是认的）。
- 判断伪装是否生效请看「引导加载程序已锁定 / 谷歌硬件根证书」两行 + 管理器 TEE 看板的引擎结论；
  第三方验机工具（vvb2060 密钥认证、Play Integrity）没有这种探针。这条说明已写进「关于这个检测工具」。

---

## v31109–v31111 · 2026-10-15 · 挂载态 Magisk 路线收尾 + 模块仓库官方源搬家 + 远程模块助手补完

> 类型：缺陷修复 + 功能补完（对外可见：挂载态首页/安装页、超级用户页授权与开关、5.10 以下的
> 修补流程、模块仓库源、远程模块助手的分享与接收）
> 提交范围：本地修复，待随下一版发版

### 修复：挂载态（5.10 以下）的设备终于显示成「Magisk 路线」

- 首页原来只用 `ksuVersion != null` 判断"在跑"，挂载态设备（没有 KSU 驱动）因此掉进
  `home_unsupported`，显示"现在只支持 GKI 内核" —— 而它正是 Magisk 路线的目标机型。
  现在路线判据统一成一处（`ui/util/RootRoute.kt` 的 `isMountState` = 没有 KSU 驱动应答
  且内核 <5.10）：首页/灵动岛显示「Magisk 路线（5.10 以下挂载态）」+ 正在跑的 magiskd 版本，
  GhostLock 提权入口（内核态专有）在挂载态不再出现。
- 「<5.10 但有 KSU 驱动（KPatch）」是**内核态**：它现在只看到 KernelPatch 那一项，再也看不到
  任何 Magisk 入口；反过来"内核态 + 另有真 Magisk"才算冲突（模块页照旧提示）。

### 修复：挂载态 Magisk 修补流程的载荷不再拷进 app 私有目录（Android 10+ 的 W^X）

- `cacheDir` 属于 `app_data_file`，Android 10+ 的 `untrusted_app` 对它**没有 execute**，
  拷进去的 `magiskboot`/`busybox` 会被 `Permission denied`。改成官方 App 的做法
  （`MagiskInstaller.kt::extractFiles` 的非 stub 分支）：把 `nativeLibraryDir` 里的载荷
  **软链接**到工作目录，execve 解析到真实 inode，脚本里的 `./magiskboot` 才跑得起来。
- LEGACYSAR 也从"只看 `ro.build.system_root_image`"改成 Magisk 官方判据（`/proc/mounts` 的根
  是 `/dev/root`），并在安装页给出手动覆盖开关（默认显示「自动」，判错可以强行打开/关闭）；
  自动探测挪到 IO 线程，不再压在组合期。

### 修复：挂载态的每一处写入都会回读校验（原来可能静默失败）

- `magisk --sqlite` 的退出码**恒为 0**（官方 v30.7：客户端读到行就 `return Ok(0)`，magiskd
  那侧把 SQL 的返回值丢掉），所以只写不回读等于没有错误处理。现在 `writePolicy`（允许/拒绝/
  询问/受限、通知、日志）、`removePolicy`（撤销）、`setZygisk` 都在**同一条 root shell** 里
  写完立刻读回同一行/同一开关，对不上就抛 `MagiskRoot.Unavailable`；DenyList 强制开关按官方
  判据（`--denylist status` 的退出码）回读。依旧是同一张表、不建影子表、不缓存。

### 修复：挂载态装完模块不再"假装软重启"

- `ksud soft-reboot` 在挂载态必然失败（内核里没有 KSU 驱动，UAPI 校验过不去），原来只记一行
  日志就 `Ok(())`，管理器于是显示"已重启"而设备根本没重启。现在 ksud 真的返回错误（退出码
  非 0），管理器在挂载态直接**退回真重启**；内核态行为不变。

### 修复：busybox 的 applet 真的可用（二次修补不再丢 SHA1）

- 载荷里的 `busybox` 原来只是摆在工作目录里、没人铺 applet：官方 `grep_prop()` 依赖的
  `dos2unix` 因此可能解析不到，`boot_patch.sh` 取 `config.orig` 的 SHA1 失败 → 原厂备份链
  断掉（还原原厂 / OTA 失效）。现在按官方 magiskd 的做法跑 `busybox --install -s <workdir>`
  并让 `<workdir>` 排在 PATH 最前；同时改正了"`TMPDIR` 保护工作目录"的错误注释
  （`util_functions.sh` 会把 `TMPDIR` 重写成 `/dev/tmp`）。

### 修复：超级用户页的首次授权引导（Magisk 被隐藏时不再是一页坏界面）

- `magisk` CLI 探测失败时先显示原始错误，再补一条"CLI 找不到、请确认已安装并已授权"的说明；
  只有真正"表里一行都没有"才显示"还没有应用申请过 root"。Magisk 包名被随机化（隐藏应用）
  时，"打开 Magisk 应用"按钮会消失，现在改为显示"去隐藏图标里批准本管理器"的说明。

### 变更：自研挂载态入口在没有 KSU 驱动且已装官方 Magisk 时拒绝执行

- `ramdisk-patch` / `install-mount-state` / `daemon` / `mount-state-status` / `magic-mount` /
  `su-list|su-grant|su-revoke` 这些入口，在**没有 KSU 驱动应答**且检测到官方 Magisk
  （`/data/adb/magisk.db` 或 Magisk 自己的二进制）时报错退出并指向 Magisk 路线 —— 同一台机器
  上不会再出现第二套 root 实现。判据用驱动是否应答，所以内核态设备（含 <5.10 的 KPatch）
  即使另装了 Magisk，`daemon`/`su-*` 这些正常功能照旧可用。
- `xudc root-mode` 与 `root_mode.rs` 的措辞不再声称挂载态是"KernelPatch 注入 + 挂载"的自研
  实现。口径统一：内核版本读不出来时按"非 GKI"（= 挂载态）处理，与管理器 `Kernels.kt` 一致。

### 修复：模块仓库的「官方源」不再指向已经 404 的旧地址

- 官方索引已搬到 `https://modules.kernelsu.org/api/v1/modules.json`（旧 `modules.json` 现在
  返回 404，且形状从裸数组变成 `{schemaVersion, modules:[…]}`）。管理器现在两个地址、两种形状
  都认，字段也做了映射（`id/name/stable{version,versionCode,publishedAt}/stars/authors[].url`）；
  点「官方源」看到的就是官方仓库，不再"选了官方、看到自家模块"。
- 详情页：官方 v1 的说明是单独一个 HTML 路径（`api/v1/modules/<id>/readme`），资产在
  `releases[].zip` 里。旧的 `module/<id>.json` 已 404，过去任何模块点进"说明"都永远转圈。
  现在两个协议都试，并且"确实没有说明/没有可下载版本"会给出空态，不再无限转圈或白屏。
- 自建仓库的模块详情页不再硬编码两个必然 404 的外链（官方站点详情页、不存在的
  `KernelSU-Modules-Repo` 组织），改用作者链接 + 详情里返回的主页/源码地址。
- 源回退提示改成"`%1$s` 不可用 · 已改用 `%2$s`"，说清真正生效的是哪一个源。

### 新增：模块 zip 的 sha256 端到端校验

- 模块仓库的索引由 `scripts/build_index.py` 在生成 `modules.json` 时写入每个 zip 的
  `latestRelease.sha256`（自建仓库以实际字节复算，作者仓库以实际下载内容复算）；管理器下载完
  校验一次，不匹配的文件当场丢弃、不进入"可安装"状态（哈希在 IO 线程算，不卡界面）。

### 补完：远程模块助手（分享 / 接收）

- **免登录出码**：以前唯一的出码入口要求登录 Hub；现在可以直接把链接编成 XEC2 加密码
  （`RemoteModuleCodec.encodeAll`）复制走，接收端本来就支持。
- **停止**：刷入过程中可以叫停（在模块之间生效；`flashModule()` 是阻塞调用，代码注释里写明）。
- **上传**：多选上传时部分失败不再丢掉已成功的链接；超过 500 MB（接收端硬上限）在选文件时
  就拦下；上传体改成定长流式（进度是真实网络进度，也不再整包进内存）；上传成功但未入库时
  给出"提交到模块仓库索引"的入口与说明。
- **会话**：`/api/me` 改用 POST（服务端只在 POST 上注册，GET 一律 404），进页面校验一次缓存
  的登录态，过期就清掉并提示；退出登录的提示文案也修正了。
- 定位：新增 `_scratch/check_modrepo_contract.py`（71 条断言）把"官方索引地址/双 schema/
  详情页空态/sha256 贯通/App↔Hub 路由/两个端口/新增字符串成对"钉住，并且联网核对
  `modules.kernelsu.org/api/v1/modules.json` 与自建索引里声明的 sha256 是否等于 zip 真实字节。

### 修复：TEE 引擎没跑时看板一定有按钮可点

- 原来「接管引擎」只在"外部 tricky_store 模块占位、但它的引擎没起来"时才出现。另一种同样
  致命的形态是**没有任何外部模块占位、内置引擎自己没起来**（资产没落盘、supervisor 崩了、
  注入失败、被杀掉而看护还没轮到）—— 那时看板只会说"引擎未运行"，却一个可点的按钮都没有。
  现在判据改成"引擎没跑且内置资产在位"，并新增一行说明（"内置引擎没有在跑，也没有外部模块
  占位 —— 点「接管引擎」把它拉起来"），用户不必靠 ADB 才能自救。

### 构建：载荷在打包/重签之后再复核一次

- CI 的 repack job 新增一步，拆开**签发出去的** APK，逐条核对 15 个 Magisk 载荷条目的
  sha256（与下载步骤同一份 pin），掉了或变了就 fail；`THIRD_PARTY_NOTICES.md` 也补齐了
  APK 摘要与 15 个逐文件摘要，并写明哪些来自上游发布件、哪些可复现及复算方法。

---

## v31103–v31107 · 2026-10-13 · 5.10 以下改走 Magisk 官方修补（方案甲）+ 管理器双向管 root

> 类型：路线切换 + 新增功能（对外可见：<5.10 的安装方式、超级用户页、模块安装通道）
> 提交范围：`bc9029e5..41506e67`（发版 v31103 → v31107）

### 变更：<5.10 的 root 改用 Magisk 官方修补（方案甲）

- 安装页在非 GKI（<5.10）分支新增 **「Magisk 修补（5.10 以下的内核）」**：管理器不做任何
  boot 修补算法，只按官方 `boot_patch.sh` 的目录契约摆好载荷（`magiskboot` / `magiskinit` /
  `magisk` / `init-ld` / `busybox` / `stub.apk` / `util_functions.sh`）并以 `BOOTMODE=true`
  跑官方脚本，把产物 `new-boot.img` 导出给用户刷入。
- 高级开关四个，全部对应官方环境变量（默认全关，与 Magisk 默认一致）：
  `KEEPVERITY` / `KEEPFORCEENCRYPT` / `PATCHVBMETAFLAG` / `RECOVERYMODE`；`LEGACYSAR`
  由管理器判定后传入。A-only legacy SAR 的官方答案是 **`RECOVERYMODE=true` 刷 recovery**。
- 载荷版本固定 **v30.7**，CI 按 **APK sha256 + 每个载荷文件 sha256** 校验后解包到
  `assets/magisk/` 与 `jniLibs/<abi>/`（不进源码树）；GPL-3.0 署名、来源与"未修改"声明见
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

### 新增：挂载态的「超级用户」页 = Magisk 策略表的前端（双向）

- 管理器新增按路线的判定：**驱动是否应答 + 内核是否 GKI**（都不需要 root）。非 GKI 且无驱动
  ⇒ 挂载态：这台设备上的 root 就是 Magisk 的 root。
- **超级用户页**直接读写 Magisk 自己的策略表（`magisk --sqlite` / `magisk --denylist`）：
  权限四态（询问 / 允许 / 拒绝 / 受限）、通知、日志、撤销、Zygisk 开关、DenyList 强制状态
  与条数，并标出「本管理器」自己那一行。**不建影子名单、不缓存授权** ⇒ Magisk App 与本
  管理器两边改一边立刻一致；本管理器的 root 授权也在同一张表里，Magisk 那边看得到、收得回。
- 授权框永远由 Magisk 弹（它只认自己签名的管理器），管理器不会绕过它自己发 root。
- 挂载态的 root shell 改为直接走设备的 `su`（原来先试 `libxeccli.so debug su`，没有内核驱动
  时必然拿不到 root），并且每条命令新开一条 shell —— 授权被撤销或首次被拒之后不会留死壳。

### 变更：模块安装通道

- 挂载态下刷入模块改走 **Magisk 官方安装器**（`magisk --install-module`），模块的
  `customize.sh` 用 Magisk 的 `ui_print` / `set_perm` / `replace` 语义；内核态仍走
  `ksud module install`。启用 / 禁用 / 卸载继续用两边共用的 `disable` / `remove` 标记文件。

### 移除：自研挂载态路线从界面撤下

- `InstallMethod.RamdiskPatch` 及其界面与字符串全部撤下；`xudc ramdisk-patch` 与 `xecinit`
  代码保留为实验，不再对外推荐。
- 「与 Magisk 冲突、模块不可用」不再出现在 <5.10 设备上（那是内核态与真 Magisk 同时存在时
  才有的真冲突）；首页该位置改为「Magisk 路线（5.10 以下挂载态）」。

### 兼容性

- **GKI 2.0 / 内核态（5.10+）行为不变**：Magisk 相关资源与逻辑只出现在非 GKI 分支；
  `_scratch/check_root_mode_isolation.py`（51 条断言）与 CI 全量构建（8 个 LKM、ksud、
  xecinit、管理器 APK）保证这一点。
- <5.10 使用说明见 [docs/mount-state-root-guide.md](docs/mount-state-root-guide.md)。

---

## v31001 · 2026-10-06 · 许可合规整改：XecHide 下架、Zygisk Next 移出分发、上游署名补全、迁移新仓库

> 类型：合规与分发调整（对外可见：Release 资产与资源包内容变化）

- **下架 XecHide**：应用隐藏引擎源码、CI 工作流与 Release 资产整体移除，不再分发。
- **移除 Zygisk Next 分发**：其许可证不允许第三方再分发。Release 与紫罗兰资源包均不再附带该组件；需要 Zygisk 框架的用户请从官方仓库（LSPosed/ZygiskNext）获取——自装 Zygisk 后资源包内 HMA 模块即可正常启用。
- **签名密钥出库**：`xecpro-key.jks` 从仓库与全部 git 历史中移除，改由仓库 Actions Secrets 注入 CI（同一把密钥，签名结果不变，APK 升级链不受影响）。
- **上游署名补全**：新增根 README 与 THIRD_PARTY_NOTICES.md；应用内「开发者名单 → 致谢」补充 KernelSU（weishu/tiann）与 HMA-OSS、TEESimulator-RS、Tricky Addon、susfs4ksu、LSPosed 等上游致谢；README 中明确「内核 GPL-2.0 / 用户态 GPL-3.0」的许可结构与上游归属。
- **内置模块补 NOTICE**：`builtin/` 四个模块目录各附 NOTICE.md 注明上游与许可。

---

## v30056 · 2026-09-14 · XEC Fluid Glass 全局 UI 重写

> 提交范围：`60b825b..9f2fef2`（4 个提交）
> 规模：134 个文件，+3304 / -11701 行（净减约 8400 行）
> 版本号：`versionCode = 30056 = 30000 + 提交总数(56)`，`versionName` 由 CI 打 tag 时的 `git describe` 决定

### 新增：自有的设计语言

管理器的外观此前只是 KernelSU / miuix / Material3 两个上游主题的转发结果，本次改为一套自有、可命名的设计语言 **XEC Fluid Glass**：深墨绿灰底（`#0B0F10`）+ teal 强调色（`#12B886`），设计原则是「底是静的，玻璃是动的，光是水的」。

新增 `ui/design/` 三层结构，上层只依赖下层：

| 层 | 内容 | 职责 |
| --- | --- | --- |
| L1 `design/token/` | `XcColor`、`XcShape`、`XcMotion`、`XcTypography`、`XcElevation`、`XcTheme` | 纯数据令牌，经 `CompositionLocal` 下发 |
| L2 `design/glass/` | `XGlassSurface`、`XGlassCard`、`XGlassBar`、`XGlassDialog` | 玻璃表面，运行时能力三档降级 |
| L3 `design/liquid/` | `WaterDrop`、`XcIndication` | 点击水滴特效 |

全圆角化：`XcShape` 提供 `xs 8dp / sm 12dp / md 16dp / lg 22dp / xl 28dp / bar 32dp / pill 999dp`，**任何矩形表面都不再使用 `RectangleShape`**。

### 新增：全局水滴交互

- `Modifier.xWaterDropClick(onClick, shape)`：波纹裁剪在控件圆角内，并叠加 `pressScale` 按下收缩。扩散直径 2.2× 控件短边、上限 160dp，时长 620ms，起始不透明度 0.42，两层波（第二层滞后 80ms）。
- `XDropletHost`：包住整个应用根节点，用祖先级 `pointerInput`（Initial pass、不 consume）观察任意按下点，在顶层绘制扩散光晕——**没有单独改造过的控件也自动带水滴**。
- 短边 < 48dp 的控件只做收缩、不扩散；内置 `LocalXWaterDropEnabled` 可整体关闭。

### 新增：玻璃对话框体系

- **弃用平台 `WindowDialog`**：切换 window 会让 `LayerBackdrop` 失效（模糊与折射全部丢失），且它没有任何 `Shape` 参数，无法满足圆角要求。改为**同窗口玻璃浮层**，由 `XDialogHost` 统一承载；根组合里建立整窗 backdrop 并通过 `LocalXDialogHost` / `LocalXDialogBackdrop` 下发，返回键语义按平台 `Dialog` 补齐。
- **新增 `XDialog` / `XDialogTitle`**：「内容由调用方自绘」的对话框改为向宿主登记，由根层 `XDialogHost` 绘制，避免 `XGlassDialog` 的 `fillMaxSize()` 全屏浮层在 `LazyColumn` item / `Card` 深子树里被裁切。
- 迁移全仓 **9 处** `OverlayDialog` 调用点：`SendLogDialog`、`ChooseKmiDialogMiuix`、`UninstallDialogMiuix`、`RootProfileConfigMiuix`（Groups / Flags / Caps / SELinux 四个面板）、`SulogMiuix`（`SulogDetailDialog`）、`ModuleMiuix`（`ModuleShortcutDialog`）。全仓 `OverlayDialog` 代码引用归零。
- 对话框补上安全区约束与面板内滚动，长文案不再把按钮顶出屏幕。

### 移除：Material / Miuix 双轨

`UiMode` 与 25 组 `XxxMiuix.kt` + `XxxMaterial.kt` 成对实现是「和 KernelSU 一模一样」的结构性原因，本次收敛为单轨：

- 删除设置页的 **UI 模式开关**、`UiMode.kt`、`LocalUiMode`、`Theme.kt` 里的分发、`SettingsUiState.uiMode` / `onSetUiModeIndex` 以及 `settings_ui_mode*` 字符串资源。
- 删除 **44 个** Material / 双轨实现文件：25 个页面/组件 `*Material.kt`、`material/Expressive*.kt` 全家、`material/SearchBar.kt`、`SendLogBottomSheet.kt`、`SnackBar.kt`、`TonalCard.kt`、`SegmentedList.kt`、`TopBarBackButton.kt`、`profile/dialogs/MultiSelectDialog.kt`、`SingleSelectDialog.kt`、`dialog/DialogMiuix.kt`、`theme/MaterialTheme.kt`、`theme/ThemeExt.kt`、`theme/Type.kt`、`WebUIMaterial.kt` 等。
- 收敛后以 miuix 为渲染后端（保留 Material3 依赖供未及改造处使用）。

### 修复

- **13 条编译阻断**：`MiuixTheme` 里照搬了 Material3 的 9 个 miuix 根本不存在的颜色槽位（`surfaceContainerLow/Lowest/Dim/Bright/Tint`、`onSurfaceVariant`、`outlineVariant`、`inverseSurface`/`onInverseSurface`）。miuix 的 `Colors` 是 MD3 `ColorScheme` 的精简子集，共 53 个槽位，多写一个就报 `No parameter with name ... found`。另修 `RectangleShape` 的包路径（在 `androidx.compose.ui.graphics`，`foundation.shape` 下无此符号）与 `Retained` 的 `value` 缺省值。
- **全局色偏**：miuix 的 `keyColor` 只在 Monet 档生效，默认 System 档下 `primary` 仍是 miuix 蓝，导致按钮、开关等 **20+ 处**强调色与 XEC 主题不一致。改为用 materialkolor 从 `accentSeed` 自派生整套强调色系并逐槽写回。
- **语义色对比度**：新增容器态底色 `dangerTint` / `warningTint` / `successTint` 及前景令牌 `onDangerTint` / `onWarningTint` / `onSuccessTint` / `onSemanticSolid`。语义实色直接当文字时对比度仅约 3:1，故朝 `text` 方向混 55% 拿到 7:1 以上。
- **`BlurredBar` 的折射从未生效**：此前用 `RectangleShape` 作为 `drawBackdrop` 的 shape，而 `lens()` 内部要求 `shape as? CornerBasedShape`，取不到就直接 `return`——所以「液态玻璃」只剩模糊。顺带修掉顶栏/底栏四角是直角的问题。
- 全仓 `isDynamicColor` 硬编码兜底与 `DpSize` 引用归零。

### 兼容性

- `minSdk 31`。玻璃按运行时能力**三档降级**，低版本不崩溃、不黑屏：
  1. 支持 AGSL（API 33+）→ `vibrancy + blur + lens` 真实折射；
  2. 支持 `RenderEffect` → `textureBlur`；
  3. 都不支持 → 半透明纯色 + 描边。
- `DARK_AMOLED` 档位下 `backdrop` 取纯黑，降低玻璃不透明度、改用描边区分层次。
- **保留不动**：`ColorMode`（含 `DARK_AMOLED`）、`keyColor`、`paletteStyle`、`colorSpec` 及其设置项。

### 视觉变化提示

- 对话框标题由「居中 title4 / Medium」统一改为「左对齐 SemiBold」（`XDialogTitle`，可选副标题）。
- `SulogDetailDialog` 的 `weight(1f, fill = false)` 改为 `heightIn(max = 420.dp)`，因为新宿主不再提供可分配 weight 的父容器语义。
- 迁移后各对话框不再自带 `verticalScroll`：宿主面板内层已统一滚动。

### 构建与验证

CI run `34791687327`（sha `9f2fef2`）已跑完，结果如下：

| Job | 结果 |
| --- | --- |
| `build-manager` | success（自 `f6a0f14` 以来 manager 首次编译成功） |
| `repack-manager` | success |
| `build-ksud`（x86_64 / aarch64-linux-android） | success |
| `build-lkm` ×8 | success |
| `generate-key` / `build-ksuinit` | success |
| `build-ksud-extra (aarch64-apple-darwin)` | **failure（既有问题）** |

关于最后一条：`build-ksud-extra (aarch64-apple-darwin)` 在**重构前的基线提交** `60b825b`、`7b37d88` 上同样失败（其余 4 个 `build-ksud-extra` 因矩阵 fail-fast 被 cancelled），是长期既有问题，与本次 Kotlin 改动无关。

静态校验全绿：花括号配平（190 个 `.kt` 文件）、无残留引用已删除符号、调用点参数逐一对齐（13 个声明）。

---

## 附：本版本相关提交

| 提交 | 说明 |
| --- | --- |
| `f6a0f14` | refactor(manager): 全局 UI 重写为 XEC Fluid Glass，接入水滴特效与玻璃对话框 |
| `15b8bd5` | fix(manager): 修复 13 条编译阻断（miuix 槽位 / RectangleShape 包路径 / Retained 缺省值） |
| `3d904e3` | fix(manager): 清除 miuix 动态色兜底造成的全局色偏 |
| `9f2fef2` | fix(manager): 玻璃对话框收敛收尾——全仓 OverlayDialog 调用点迁移到 XDialog |

设计文档：`docs/superpowers/specs/2026-09-14-xecpro-ui-global-refactor-design.md`
