# 在线反馈中转（腾讯云函数 SCF）部署说明

App 的「设置 → 问题反馈」通过这个云函数把反馈**免登录**提交到 GitHub 仓库 Issue：

```
手机 App（填反馈，可选附带最近 5 天调试日志）
   │  HTTPS POST JSON
   ▼
腾讯云函数（本目录 index.js，令牌只存在这里的环境变量）
   │  GitHub API 创建 Issue
   ▼
https://github.com/li-xiaocui/express-helper-voice/issues  （标题：[用户反馈] …）
```

可写仓库的令牌只保存在云函数环境变量，不会随 APK 分发。

---

## 一、生成 GitHub 细粒度令牌

1. 登录 GitHub → 右上角头像 → **Settings** → **Developer settings** → **Personal access tokens** → **Fine-grained tokens** → **Generate new token**。
2. Token name：如 `feedback-issue-bot`；Expiration：按需（如 1 年，到期重新生成并替换环境变量）。
3. Repository access：**Only select repositories** → 选择 `li-xiaocui/express-helper-voice`。
4. Permissions → Repository permissions：`Issues` 设为 **Read and write**（`Metadata` 会自动变为 Read-only）。
5. 点 Generate token，复制 `github_pat_...`（只显示一次）。

## 二、创建函数

1. 打开腾讯云函数控制台：https://console.cloud.tencent.com/scf → **函数服务** → **新建**。
2. 选择「从头开始」：
   - 函数类型：**事件函数**（如界面提供 **Web 函数** 也可以，代码通用）
   - 运行环境：**Node.js 18**（16 / 20 也兼容）
   - 内存 128MB、超时 15 秒
   - 函数名称：如 `express-helper-feedback`
   - 提交创建。
3. 进入函数 → **函数代码** → 在线编辑 `index.js`，用本目录 `index.js` 的**全部内容**粘贴替换 → 点 **部署**。

## 三、配置环境变量

函数 → **函数配置** → 编辑 → 环境变量：

| 变量 | 值 | 说明 |
|---|---|---|
| `GH_TOKEN` | 第一步生成的令牌 | **必填**，只在函数环境变量里保存 |
| `GH_REPO` | `li-xiaocui/express-helper-voice` | 可选，默认就是它 |
| `APP_KEY` | 自定义一串字符 | 可选，暂不填 |

保存。

## 四、创建 HTTP 访问入口

**事件函数**：函数 → **触发管理** → **创建触发器** → 触发方式 **API 网关**：

- 新建 API 网关服务，名称如 `feedback-api`
- 环境：`release`
- 请求方法：`POST`（想用浏览器测可同时选 `GET`）
- 路径：`/feedback`
- 集成响应：保持开启（关闭也能用，App 两种都兼容）
- 提交

若提示 API 未发布：打开 API 网关控制台 → 服务 `feedback-api` → **发布** → 发布到 `release` 环境。

之后在函数的「触发管理」里就能看到访问地址，形如：

```
https://service-xxxxxxxx-xxxxxxxx.gz.apigw.tencentcs.com/release/feedback
```

> 若新建的是 **Web 函数**：函数详情页会直接给出「访问地址」，无需配置触发器，跳到第五步。

## 五、测试

```bash
curl -X POST -H "Content-Type: application/json" \
  --data "{\"content\":\"部署测试：在线反馈测试\",\"version\":\"1.98\",\"device\":\"curl\",\"android\":\"test\"}" \
  "把上面的访问地址粘贴到这里"
```

成功时返回类似：

```json
{"ok":true,"url":"https://github.com/li-xiaocui/express-helper-voice/issues/123","number":123}
```

然后打开 https://github.com/li-xiaocui/express-helper-voice/issues 应能看到标题为 `[用户反馈] 部署测试：在线反馈测试 · v1.98` 的 Issue；测试完可关闭该 Issue。

> 返回的是被包了一层的 `{"statusCode":200,"body":"{\"ok\":true,...}"}` 也算成功（App 会自动拆包）。

## 六、交给 App

把访问地址发给开发者，填入 `FeedbackManager.ENDPOINT` 并重新编译发布后生效。

## 备注

- 令牌怀疑泄露：到 GitHub 撤销旧令牌、重新生成，再更新函数环境变量即可，App 无需改动。
- 若被刷量：在 API 网关限制 QPS / 开启鉴权，或设置 `APP_KEY`（App 端也需要同步）。代码中单条大小已有限制（反馈 3000 字、日志 4 万字）。
- 日志原样上传，不做脱敏（用户要求）；提交页有明确提示。
