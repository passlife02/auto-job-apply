# auto-job-apply · Get Jobs 个人增强版

多平台自动投递 + AI 定制简历 / 招呼语 + 图片简历

在开源项目 **[loks666/get_jobs](https://github.com/loks666/get_jobs)** 的基础上做的个人增强版：原版提供 BOSS 直聘 / 猎聘 / 51job / 智联招聘 的自动投递与 Web 管理台；本仓库在此之上补齐了更多平台、AI 定制简历、AI 打招呼语、图片简历、本地匹配规则引擎与轮换投递脚本。

> 协议：PolyForm Noncommercial 1.0.0（仅非商业使用），与上游一致，版权归原作者 loks666 及本项目贡献者所有。
> 本仓库已脱敏：姓名、邮箱、手机号、学校、公司、证书等均为示例占位（李华 / example@example.com / 13800000000 / 示例大学），不包含任何 API Key、Cookie、数据库、投递记录、个人照片与简历文件。

## 功能特性

- **7 个投递平台**：BOSS 直聘、猎聘、51job、智联招聘、应届生求职网（校招网申）、鱼泡直聘、赶集直聘
- **AI 定制简历**：按 JD 生成对口简历 HTML → Chrome 无头渲染为 PDF，自动上传为附件简历（含证件照）；文件名 `叶放-<岗位>.pdf` 式命名
- **AI 打招呼语**：读取 `ai.prompt` 模板 + 职位描述，生成 300~450 字自然口语招呼语；BOSS 投递可同时发送 AI 定制图片简历
- **图片简历**：`BossResumeImageService` 管理 `data/boss/resume/resume.png`（管理页可上传）
- **本地匹配规则 `job-match.json`**：标题强方向词 / 排除词打分、黑名单（公司 / 岗位 / HR）、HR 活跃度过滤、期望薪资区间过滤
- **投递记录与分析**：每个平台独立数据表 + 前端分析页（投递转化分析）
- **轮换投递脚本 `scripts/rotate_platforms.py`**：按顺序依次启动各平台任务（前一个跑完再切下一个），平台每日上限自动跳过；创建 `rotate.stop` 即停止
- **Web 管理台**：Next.js（`front/`）+ Spring Boot 后端（`src/`），界面地址 `http://localhost:6866`

## 相对上游的改动（本次个人增强）

| 类型 | 提交时统计 | 说明 |
|---|---|---|
| 新增文件 | 71 | 3 个新平台整套代码（鱼泡 / 赶集 / 应届生）、AI 简历与招呼语服务、匹配规则引擎、前端新页面等 |
| 改造文件 | 24 | `Boss.java`、`Job51.java`、`ZhiLian.java`、`Liepin.java`、`PlaywrightManager.java`、`Platform.java`、前端侧边栏等 |
| 与上游一致 | 177 | 原版基础框架（实体 / Mapper / 通用工具等） |

上游文档、收款码、QQ 群等与项目无关的内容已一并移除。详细到文件的清单见 **[增强说明.md](增强说明.md)**。

## 快速开始

1. 安装 **JDK 21**（Gradle Wrapper 随仓库提供，无需另装 Gradle）
2. 准备数据库：将原项目 Releases 的 `getjobs.db.template` 放到 `db/getjobs.db`（不在本仓库内）
3. 启动后端：`.\gradlew.bat bootRun` 或 `powershell -File start-local.ps1`
   - 后端接口 `127.0.0.1:9527`，管理台 `http://localhost:6866`
   - 前端源码在 `front/`（Next.js 16 / React 19），已构建产物在 `src/main/resources/dist/`，可直接被后端托管；修改前端后运行 `cd front && npm run build:prod` 重新生成
4. 打开管理台 →「环境配置 / AI 配置」填入自己的 API Key 与模型（OpenAI 兼容，如 DeepSeek）
5. 各平台登录后，在对应平台页面配置关键词、城市、薪资、学历、经验等筛选条件，点击开始投递
6. （可选）多平台轮换：`python scripts/rotate_platforms.py`（需后端已启动）

## 搜索配置

- **`config/搜索配置.json`**：从本地数据库导出的各平台搜索设置——关键词（28届、2028届、实习生、校招、运维、网络工程师、技术支持、测试、软件开发、Python、Unity、电气、电力、自动化、新能源、储能等）、城市、薪资 / 学历 / 经验 / 公司规模等筛选项、BOSS 黑名单、打招呼语、AI 提示词（已脱敏，可直接参考或导入）
- **`job-match.json`**（与 `src/main/resources/job-match.json` 相同）：本地岗位匹配与招呼语规则

## 目录结构

```
src/main/java/com/getjobs/        后端（Spring Boot + MyBatis + Playwright）
  application/                    控制器 / 服务 / 实体 / Mapper / 配置
  worker/                         各平台自动投递实现（boss、liepin、job51、zhilian、yupao、ganji、yjs、match）
src/main/resources/               配置、job-match.json、前端 dist 产物
front/                            前端源码（Next.js）
scripts/rotate_platforms.py       多平台轮换投递脚本
config/搜索配置.json              导出的搜索配置
job-match.json                    本地匹配规则
增强说明.md                       相对上游的详细改动清单
```

## 隐私与密钥

- 所有 API Key、Cookie 只在本地运行时写入（管理台 / 数据库 `config`、`cookie` 表），不在此仓库
- `.gitignore` 已排除 `db/`、`*.db`、`browser-data/`、`.env`、`data/`、`resume_work/`、`.gradle-home/`、日志等运行产物