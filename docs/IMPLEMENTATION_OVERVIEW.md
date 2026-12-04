# PDSync (`pixel-dungeon-sync`) 项目实现说明

本文档整理了当前项目的模块划分、架构设计、核心数据结构与算法、关键业务流程，以及代码库中存在明显“过度实现”的结构性特征，供后续架构精简与重构参考。

---

## 1. 模块划分与代码规模

项目根目录通过 [`settings.gradle.kts`](../settings.gradle.kts) 声明了 3 个 Gradle 子工程（`core`、`desktop`、`android-app`），并包含源码复用目录、独立辅助工程及服务端/构建工具：

| 模块 / 目录 | 源码文件数 | 职责定位 |
| :--- | :--- | :--- |
| [`core`](../core) | 185 (kt/java) | 核心领域模型、Simple Content-Hash 同步协议、WebDAV 传输、本地锁/备份、路径与 JAR 识别、托管账号客户端、国际化文案 |
| [`shared-ui`](../shared-ui) | 74 (kt) | 非独立 Gradle 模块，以源码目录形式同时编入 `desktop` 与 `android-app` 的 Compose (Material 2) 跨端 UI |
| [`desktop`](../desktop) | 67 (kt) | 桌面端入口、4 步向导、JAR 进程监控与启动器、桌面端同步与本地文件适配器 |
| [`android-app`](../android-app) | 366 (java/kt) | Android 主应用（含 5,619 行的 `MainActivity.java`、APK 修补重签名、Root/Bridge 双后端、自动同步前台服务） |
| [`android-helper`](../android-helper) | 22 (java) | 免 Root 模式的存档桥组件（编译为 `bridge-runtime.dex` 注入目标游戏 APK，暴露 `SaveBridgeProvider`） |
| [`android-root`](../android-root) | 36 (java/c) | Root 模式子进程运行器（`RootRunner`）、事务性恢复引擎及 JNI `renameat2` 原生库 |
| [`server`](../server) | 35 (py/patch) | 托管 WebDAV 后端套件（SFTPGo + 507 配额补丁、`auth_v2` 网关、`managed-service`、`manual-orders` 账本、`feishu-renewal-bot`） |
| [`tools`](../tools) | 36 (py/sh/java/c) | 跨平台构建与打包工具（`android-rebuild`、`android-root-native`、`windows-portable`、`ci`、`app-icon`） |

---

## 2. 总体架构设计

### 2.1 客户端分层架构

```mermaid
flowchart TB
    subgraph UI["表现层 (shared-ui + 平台壳)"]
        SharedUI["shared-ui (Compose Material 2)<br/>SharedAppShell / SharedHomeScreen / SharedConnectionController"]
        DesktopShell["desktop/Main.kt<br/>Desktop*Adapter"]
        AndroidShell["android-app/MainActivity + ComposeView<br/>Android*Composition"]
    end

    subgraph Platform["平台访问与控制层"]
        DesktopAccess["GameLauncher / GameProcessDetector<br/>DesktopSimpleSession / DesktopSyncAccess"]
        AndroidFacade["AndroidSyncFacade + SyncRuntime<br/>GameAccessBackend (BridgeClient | RootGameBridge)"]
    end

    subgraph Core["core 领域与协议层"]
        Session["SimpleSaveSync / DesktopSimpleSession"]
        Protocol["WebDAV 传输 (SimpleSaveStore)<br/>SafeDavXml"]
        Domain["WholeSaveTree / SaveNode / CommitOperationMetadata"]
        Account["ManagedAccountClient / OfficialServiceRegistrationClient"]
    end

    SharedUI --> DesktopShell & AndroidShell
    DesktopShell --> DesktopAccess
    AndroidShell --> AndroidFacade
    DesktopAccess & AndroidFacade --> Session
    Session --> Protocol & Domain
    SharedUI --> Account
```

- **UI 共享机制**：[`shared-ui/src/main/kotlin`](../shared-ui/src/main/kotlin) 通过 `SharedConnectionPorts`、`SharedConnectionHost`、`SharedHomeActions`、`SharedSettingsActions` 等接口与平台解耦。虽然视觉风格遵循 [`M3_REFERENCE_CONTRACT.md`](M3_REFERENCE_CONTRACT.md)（v21-M3），但底层使用的是 `androidx.compose.material.*`（Material 2）。
- **Android 端存档访问抽象 (`GameAccessBackend`)**：[`GameAccessBackend`](../android-app/src/main/java/io/github/xyz1001/pdsync/android/GameAccessBackend.java)（继承自 `core` 的 `AndroidGameBridge`）统一封装三种模式：
  1. `EMBEDDED_BRIDGE`：免 Root，向目标游戏 APK 注入 `bridge-runtime.dex` 并重签名，通过 `ContentProviderClient` 跨进程读写。
  2. `LEGACY_HELPER_BRIDGE`：旧版独立 helper 桥接（不支持自动同步）。
  3. `ROOT_DIRECT`：Root 设备，通过 `su --mount-master` 拉起自身 APK 中的 `app_process` 子进程 [`RootRunner`](../android-root/src/main/java/io/github/xyz1001/pdsync/root/RootRunner.java) 直接读写目标游戏私有目录。

### 2.2 服务端托管架构 (`server/`)

```mermaid
flowchart LR
    Client["PDSync 客户端"] -->|"/api/register, /api/account/*"| Managed["managed-service (service.py)"]
    Client -->|"WebDAV PUT/GET/PROPFIND"| Nginx["Nginx (auth_request)"]
    Nginx -->|"/_internal/dav-authorize"| LedgerGate["ledger_gate.py"]
    Nginx -->|"转发 WebDAV"| SFTPGo["SFTPGo v2.7.6 (+507 patch)"]
    Managed --> Ledger["manual-orders SQLite 账本<br/>(Orders / RegistrationTrials / FeishuRenewals)"]
    Managed --> SFTPGoClient["sftpgo_client.py (REST API)"]
    Feishu["飞书长连接 (sdk_transport.py)"] -->|"im.message.receive_v1"| Bot["feishu-renewal-bot (DurableQueue)"]
    Bot --> Ledger
```

- **双模式配额/到期控制**：早期通过 Nginx `auth_request` 调用 `ledger_gate.py` 做上传写门禁；后续演进为将到期时间直接同步至 SFTPGo 原生 `expiration_date` 字段（`migrate-native-expiry`）。
- **507 配额补丁**：[`server/sftpgo-quota-507`](../server/sftpgo-quota-507) 给 Go `webdav` 库与 SFTPGo v2.7.6 打补丁，使存储配额超限从通用 `405` 精确返回 HTTP `507 Insufficient Storage`。

---

## 3. 核心数据结构与算法

### 3.1 存档数据格式与内容哈希编码

项目的最新存档数据采用**“ZIP 归档载体 + 全量目录树内容哈希 (`WholeSaveTree`) + 极简节点 (`SaveNode`) + 本地基线 (`baseline`)”**设计：

1. **底层归档载体（ZIP）与容量边界**（[`Core.kt`](../core/src/main/kotlin/pdsync/Core.kt#L78-L95)）：
   - 单次快照限制：`MAX_SNAPSHOT_BYTES = 64 MiB`、`MAX_SNAPSHOT_FILES = 4096`、节点元数据上限 `MAX_MANIFEST_BYTES = 2 MiB`。
   - **Android 8 空 ZIP 兼容**：由于 Android 8 `libcore` 不允许关闭零条目 `ZipOutputStream`，空存档直接生成 22 字节空 EOCD 记录（`50 4B 05 06` + 18 个 `0x00`）。
2. **全量目录树与内容哈希 (`WholeSaveTree` + `PDSYNC-FULL-TREE-V1`)**：
   - 见 [`WholeSaveTree.kt`](../core/src/main/kotlin/pdsync/WholeSaveTree.kt)，显式保留 `/` 结尾的空目录项（空字节哈希），限制 `MAX_ENTRIES = 16384`、`MAX_DEPTH = 16`，并通过 `Normalizer.Form.NFC` 检测跨平台大小写/规范化重名冲突（同时校验 Windows 保留名与非法字符）。
   - 按 UTF-8 无符号字节序排序路径后，以 `"PDSYNC-FULL-TREE-V1" + count + [pathLen + pathBytes + 32B sha256]...` 编码并求 SHA-256，生成脱离 ZIP 时间戳影响的确定性内容哈希 `hashId`。
3. **远端节点与溯源元数据**：
   - **节点元数据 `SaveNode`**（[`SimpleSaveSync.kt`](../core/src/main/kotlin/pdsync/SimpleSaveSync.kt#L10)）：极简内容寻址节点 `{ hashId, parentId, name, operation, fullTree }`，其中 `fullTree = true` 标识 `WholeSaveTree` 全量树快照。
   - **操作溯源 `CommitOperationMetadata`**（[`SnapshotMetadata.kt`](../core/src/main/kotlin/pdsync/SnapshotMetadata.kt#L50-L59)）：记录 `version = 1`、`device: DeviceIdentity(id, label)` 及 `preparedAt`（UTC ISO-8601 时间戳），仅用于 UI 展示与排查，不参与冲突裁决。
   - **本地基线 (`baseline`)**：仅在本地保存最近一次已同步的 64 位小写十六进制 `hashId`。
4. **WebDAV 云端首层目录（包名命名空间）**：
   - WebDAV 首层目录直接使用目标游戏的实际包名 `<packageName>`（例如 `com.shatteredpixel.shatteredpixeldungeon`），不使用 `"shattered"` 或 `"package-<sha256>"`（`shattered-hash`）映射，避免不同改版串档的同时保持目录语义直观。

### 3.2 同步协议与算法 (`SimpleSaveSync`)

最新同步协议采用 **Simple Content-Hash** 模型（[`SimpleSaveSync.kt`](../core/src/main/kotlin/pdsync/SimpleSaveSync.kt)、[`DesktopSimpleSession`](../core/src/main/kotlin/pdsync/DesktopSimpleSession.kt)）：

- **远端存储结构**：
  - `<packageName>/saves/<hashId>.zip`：按记录 ID 存储的不可变存档 ZIP 对象。
  - `<packageName>/saves/<hashId>.json`：对应的 `SaveNode` JSON 元数据。通常记录 ID 就是内容摘要；重新上传删除过的内容时，新记录 ID 由内容摘要 `contentHash` 和重传代次 `generation` 派生。恢复时仍校验实际内容摘要。自动备份创建新节点时记录 `automaticBackup: true`，复用已有节点时不更改其备份来源。
  - `<packageName>/latest`：纯文本可变指针，记录当前远端最新的 `hashId`。
  - `<packageName>/saves/<hashId>.deleted.json`：记录被删存档及其原父节点。读取历史时，直接后继跳过被删节点，接到其有效父节点；若 `latest` 指向已删节点，沿同一规则回退，没有父节点时云端历史为空。
- **并发控制与冲突判定**：
  - 对象与节点均通过 `If-None-Match: *` 创建；若远端已存在相同 `hashId`（`412 Precondition Failed`），直接复用原有内容与节点（保留原始 `parentId`，防止成环）。
  - 上传前比对本地 `baseline` 与远端 `latest`：
    - 若本地存档与云端最新记录的内容摘要相同，无需重复上传，直接将本地 `baseline` 对齐到最新记录 ID。
    - 若 `parent != latest` 且 `latest != null` 且未显式确认覆盖（`confirmedLatest != latest`），返回 `SaveUploadResult.Conflict(localHash, latest)`。
   - **有序写入**：按 `createObject(id, zip)` → `createNode(node)` → `setLatest(id)` 顺序提交，全部成功后更新本地 `baseline`。
- **删除**：普通历史删除只写入删除记录完成逻辑摘链，不改原始节点、ZIP 或本机游戏文件。手动上传和自动备份都可重新发布相同内容，但不会恢复旧记录或重新接回旧链。若本地基线指向被删存档，同步时按同一规则解析其父节点。
- **自动备份保留**：当前云端历史最多保留最近 3 份自动备份，超出时从最旧的开始清理。发布手动备份后，从父节点起清理连续的自动备份，遇到第一份手动备份即停止。清理时先确认删除记录，再删除对应的云端 ZIP 以回收空间；保留节点元数据和删除记录，以便其他设备解析历史和基线。

### 3.3 本地一致性、锁与安全保护算法
- **目录锁与原子写入 (`SafePaths`)**：按存档根目录哈希在 `locks/<hash>.lock` 下获取 `FileChannel.tryLock()`；写文件一律采用临时文件 + `FileChannel.force(true)` + `ATOMIC_MOVE`。
- **读写一致性守卫 (`SaveStabilityGuard`)**：读取本地存档时计算指纹，在即将执行上传或覆盖写回的边界再次执行 `requireUnchanged`，防止游戏进程在同步中途改写文件。
- **ZIP 与 XML 防护**：单包限制 `<= 64 MiB`、节点元数据 `<= 2 MiB`、文件数 `<= 4096`，并为 Android 8 `libcore` 兼容生成 22 字节空 ZIP EOCD 记录；`SafeDavXml` 预检拦截 XXE、Billion Laughs、UTF-32 与超过 64 层的 XML 嵌套。

### 3.4 自动同步与退避策略
- **桌面端 (`AutomaticUpload`)**：状态机基于文件指纹观察与静默期（`quietMillis = 2500ms`）判断存档落盘稳定，配合 `GameLauncher` / `GameProcessDetector` 确认目标游戏进程处于 `GameProcessStatus.Stopped` 后触发上传；失败后采用 `5s ~ 120s` 指数退避。
- **Android 端 (`AutoSyncService`)**：前台服务在启动游戏前进入 `ARMED` 状态，通过 `departed` / `knownReturn` 状态跟踪用户切出与返回，回到 PDSync 或检测到退出后进入 `SYNCING` 执行后台导出与上传（`LEGACY_HELPER_BRIDGE` 禁用）。

### 3.5 托管账号有效期宽限协议 (`code82`)
- 根据 [`EXPIRY_GRACE_PROTOCOL.md`](EXPIRY_GRACE_PROTOCOL.md)，客户端 `ManagedAccountClient` 将服务端 `GET /api/account/entitlement` 返回的 `expires_ms`（`source=managed_ledger`）视为带 1 年宽限的服务器截止时间，客户端统一执行一次 UTC `minusYears(1)`（2 月 29 日钳位至 2 月 28 日，`0` 表示无限期）换算为真实展示/门禁到期时间。

---

## 4. 关键业务流程

### 4.1 桌面端引导与日常同步流程
1. **引导向导 (`desktop/.../Main.kt`)**：`Page.DISCOVERY`（`ShatteredInstallationDiscovery` 扫描常见目录 + 手动选 JAR）→ `Page.PATH`（`DesktopJarSavePaths` 读取 JAR `META-INF/MANIFEST.MF` 推导 OS 默认存档路径，不做代码执行）→ `Page.CONNECTION`（登录内置托管账号或配置自定义 WebDAV，支持 `SecretStore` 系统凭据存储）→ `Page.HOME`。
2. **比对与操作**：读取远端状态与本地存档，归类为 `BOTH_EMPTY`、`LOCAL_ONLY`、`REMOTE_ONLY`、`IDENTICAL`、`DIFFERENT`、`BRANCHED`、`BLOCKED`；`Restore` 前先执行本地历史归档备份并校验游戏进程已退出。

### 4.2 Android 免 Root 注入桥流程
```mermaid
sequenceDiagram
    participant App as android-app (InstallCoordinator)
    participant Patch as GamePreparationService
    participant Sys as Android PackageInstaller
    participant Provider as 游戏内 SaveBridgeProvider

    App->>Patch: 输入原版 APK / Split APKs
    Patch->>Patch: 注入 bridge-runtime.dex 为 classesN.dex<br/>BinaryManifestPatch 注册 :pdsync_bridge<br/>ApkZipAlignment + LocalApkSigner 公共测试密钥重签名
    Patch-->>App: 输出已签名 APK 集
    App->>Sys: 引导卸载原版并安装修补版
    App->>Provider: ContentProviderClient.call(authenticate / archive / restore)
    Provider->>Provider: MainCallerAuthenticator 鉴权 + GameGuard 检查进程静止<br/>通过 ParcelFileDescriptor 管道导出或 .pdsync-restore-<uuid> 暂存恢复
```

### 4.3 Android Root 直连流程
1. `RootProcessTransport` 通过 `su --mount-master -c "CLASSPATH='<ownInstalledApk>' exec /system/bin/app_process /system/bin ...RootRunner"` 启动短生命周期 Root 子进程，并按命令类型设置 `30s ~ 135s` 超时看门狗。
2. 主进程与 `RootRunner` 通过二进制帧管道（`RootProtocol`）通信，执行 `PROBE`、`OBSERVE`、`INSPECT`、`EXPORT`、`READ_SNAPSHOT`、`RESTORE`、`RECOVER`。
3. 恢复阶段由 `RootRestoreJob` / `RootRestoreTransaction` 写入恢复日志（`RestoreJournalCodec`），保留原目录 UID/GID/mode/SELinux 上下文，并通过 JNI 加载 `libpdsync_root_atomic.so` 调用 `renameat2(..., RENAME_NOREPLACE)` 完成原子替换（严禁静默降级为普通覆盖或拷贝删除）。

### 4.4 托管账号与飞书赞赏续期流程
1. 客户端调用 `POST /api/register` (`version=2`, `action="register" | "login"`)，由 `managed-service` 协调 `RegistrationTrials`（72 小时试用）与 SFTPGo 用户创建。
2. 管理员在飞书专用群发送账号名，`feishu-renewal-bot` 通过长连接（`im.message.receive_v1`）接收事件，写入 SQLite `DurableQueue` 幂等队列，调用 `FeishuRenewals` 为账号延长 1 个 UTC 日历年并同步至 SFTPGo。

---

## 5. 当前“过度实现”的主要特征汇总（精简参考）

在对全库源码梳理过程中，以下 4 类结构性冗余最为突出，可作为后续精简的重点切入方向：

1. **极度碎片化的微类（Micro-classes）**：
   - `core/` 仍有少量 9~24 行的单函数/单接口文件（如 `WebDavRequestCheck.java`、`SavedConnection.kt` 等；`EmptySetupCompletion.kt`、`GameCloudIdentity.kt`、`SimpleSaveProtocol.kt` 等已合并收口）。
   - `android-app/src/main/java` 包含大量 16~61 行的 `*Policy`、`*Copy`、`*State` 包装类（如 `ManualPaymentCopy.java` 19 行、`InstallUiCopy.java` 21 行、`HomeArchiveReadState.java` 26 行等；`ConnectionUpdatePolicy.java`、`InstalledAppIcons.java` 等死代码已移除）。
2. **“微类碎片”与“巨无霸 Activity”并存**：尽管拆出了数十个微小 Policy 类，[`MainActivity.java`](../android-app/src/main/java/io/github/xyz1001/pdsync/android/MainActivity.java) 自身仍高达 **5,619 行（314 KB）**，将安装状态机、设置向导、诊断导出、UI 回调全部耦合在一起。
3. **Java / Kotlin 混写与跨层桥接**：`core` 的 `pdsync.i18n` 与 `io.github.xyz1001.pdsync.android` 使用 Java 编写，`core` 主体与 `shared-ui` 使用 Kotlin，`android-app` 主体用 Java 而 Compose 桥接层用 Kotlin，导致大量纯转发/转换胶水代码。
4. **过重的诊断、证据与防御性包装**：如 `BridgeDiagnostics.java`（562 行）、`InstalledSourceProof.java`、`PreparationInputEvidence.java`、`ValidatedPreparationCache.java` 等，为单次安装或读取操作引入了多层“证明/凭据”对象（已移除零引用的 `ComparisonProofState.java` 与 `HistoryArrowGeometry.java`）。
