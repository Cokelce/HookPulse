# HookPulse 开发约定

## 新增 Hook 目标

1. 在 `HookRegistry.ALL` 里 `add` 一条 `HookTarget`
2. 新建 `XxxHooks.java` 实现 `install(XposedInterface xi, ClassLoader cl)`
3. 在 `META-INF/xposed/scope.list` 加上目标包名（LSPosed 作用域默认值）
4. **图标不用管** —— 模块已声明 `QUERY_ALL_PACKAGES`，并用 launcher intent 兜底，
   `loadAppIcon()` 还做了三级降级，新目标会自动取到真实图标

## 版本号

`versionName` 用三段补丁号小步递增（`5.7.1` / `5.7.2` / `5.7.3`），大版本只在不兼容改动时升。
**每次发版 `versionCode` 必须 +1** —— Android 靠它判断升级，只改 `versionName` 不改
`versionCode` 会导致 App 内「检查更新」永远提示已是最新。

## 发布流程

```bash
# 1. 升版本号
sed -i 's/versionCode = N/versionCode = N+1/; s/versionName = "X"/versionName = "Y"/' build.gradle.kts

# 2. 构建（16KB 对齐，Android 15+ 必需）
OUT=build/outputs/apk/debug
gradle assembleDebug -x lint --offline
zipalign -f -P 16 4 $OUT/TodayWmHook-debug.apk /tmp/aligned.apk
apksigner sign --ks <keystore> --ks-key-alias hookkey \
  --ks-pass pass:*** --key-pass pass:*** --out app.apk /tmp/aligned.apk
apksigner verify app.apk

# 3. 提交 + 打 tag + 推送
git commit -am "vX.Y: ..."
git tag vX.Y && git push origin HEAD:main && git push origin vX.Y

# 4. 建 Release 并上传 APK
```

### 上传 Release 资产的坑

**必须用裸 body 上传**，不能用 `requests(files={...})`：

```python
# 正确：文件内容直接作为 body
url = f"https://uploads.github.com/repos/OWNER/REPO/releases/{rid}/assets?name={name}"
requests.post(url, headers={**H, "Content-Type": "application/octet-stream"},
              data=open(apk, "rb").read())
```

用 `files=` 会让 GitHub 收到的文件头尾带 multipart 边界（`--xxxx`），
系统安装时报 `INSTALL_PARSE_FAILED_NOT_APK`。本地校验要用 `apksigner verify`，
`zipfile` 太宽松，发现不了这种污染。

### 16KB 对齐

`zipalign` 必须用 `-P 16`（不是 `-p`）。`-p` 只做 4KB 对齐，Android 15+ 会弹
「此应用不符合 16 KB 对齐要求」。`-P` 与 `-p` 互斥，校验时也要带 `-P 16`。

## 应用内更新

- 仓库地址内置在 `UpdateChecker.DEFAULT_REPO`
- 版本比较同时支持 `v5.7`（点分版本号，比 versionName）和 `v49`（纯数字，比 versionCode）
- 有新版本时弹窗显示更新内容（markdown 自动转纯文本）+ 下载地址 + 「立即升级」

## 加壳应用的 Hook 时机

如果目标用了爱加密之类会替换 ClassLoader 的壳，`onPackageLoaded` 拿到的
default ClassLoader 里只有被抽空方法体的 stub 类，直接 hook 无效。
参考 `SoutuHooks` 的做法：先探测壳特征，再 hook
`AppComponentFactory.instantiateClassLoader` / 壳 Application 的 `attachBaseContext`，
等真实 ClassLoader 出现后再安装业务 hook。
