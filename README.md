# kele

kele 是一款自己开发的安卓代理客户端。App 本体（界面、订阅导入、节点管理、
测速、分流设置、安卓 VpnService 连接逻辑）全部自研；VMess / VLESS / Trojan /
Shadowsocks 等协议核心嵌入官方 sing-box 的 libbox 库（GPL-3.0），CI 里从
锁定的上游源码现编，不照抄、不换皮任何现成客户端。

包名 `com.tian.kele`，应用名 kele，最低安卓 7.0（API 24），arm64-v8a。

## 功能（第一版）

- 粘贴订阅导入：base64 订阅内容，或一行一个链接；支持 `vmess://`
  （含 VMess+WS）、`vless://`（含 Reality / Vision）、`trojan://`、`ss://`
  （SIP002 与旧格式）。解析失败逐行报错，节点保存在 App 私有存储。
  订阅由用户自己在 App 里粘贴导入，代码和仓库里没有任何订阅或节点信息。
- 节点列表：显示名称 / 协议 / 地址端口，点选切换，长按删除，可重新导入
  （替换或追加）、一键清空。
- 连接 / 断开：VpnService + libbox 建立真实 TUN 隧道，前台服务通知栏可
  断开；VPN 权限被拒会明确提示。连接中切换节点或模式会自动重连。
- 一键测速选最快：对每个节点测 TCP 连接延迟（界面如实标注），排序显示，
  自动选中最快节点。
- 国内直连分流开关：开 = geosite-cn 域名 + geoip-cn 地址 + 私有 IP 直连，
  其余走代理；关 = 全局代理。cn 规则集是官方 SagerNet sing-geoip /
  sing-geosite 二进制规则集，CI 按锁定 commit 下载并校验 sha256 后打包进
  APK，首次连接不依赖下载。DNS：代理域名走 DoH（经代理），国内域名走
  223.5.5.5 直连，节点域名用直连 DNS 解析（避免隧道未起时死循环）。

## 构建

GitHub Actions 云端构建（`.github/workflows/build.yml`）：

1. 拉取锁定的 sing-box 源码（v1.14.9），用其官方脚本
   `cmd/internal/build_libbox` 编出 `libbox.aar`（arm64，NDK 28.0.13004108，
   JDK 17，Go 版本取 sing-box 的 go.mod）。官方 Release 不提供 libbox.aar，
   所以必须从源码编；产物在 CI 里缓存。
2. 下载 cn 规则集（锁定 commit + sha256 校验）。
3. Gradle 8.9 `assembleDebug` 出 APK（debug 签名，后续版本同签名可直接
   覆盖升级），产物上传为 artifact `kele-debug-apk`。

本地构建需要 JDK 17、Android SDK 35、NDK 28.0.13004108、Go（版本见
sing-box go.mod），先按 workflow 里的步骤编出 `app/libs/libbox.aar` 并把
规则集放到 `app/src/main/assets/rules/`，再跑 `gradle assembleDebug`。

解析器自测（自造假节点，不用真实订阅）：

```sh
kotlinc app/src/main/java/com/tian/kele/Json.kt \
        app/src/main/java/com/tian/kele/Node.kt \
        app/src/main/java/com/tian/kele/SubscriptionParser.kt \
        app/src/main/java/com/tian/kele/ConfigBuilder.kt \
        tools/test/ParserTest.kt -include-runtime -d parser-test.jar
java -jar parser-test.jar
```

## 许可

GPL-3.0-or-later，见 [LICENSE](LICENSE)。其中包含 sing-box libbox 与
cn 规则集的第三方许可说明。分发 APK 时须同时提供对应源码（本仓库 +
workflow 里锁定的 sing-box 上游 tag）。
