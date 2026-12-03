# Samael Code

Samael Code 是一个 Java 21 终端编程助手，名字取自作者的网名 `theSamael`。交互模式支持流式对话、工具调用、计划审批、会话恢复、MCP、Skill 和多 Agent 工作树。命令行模式支持单次任务、JSON 输出和 Provider 检查。

## 构建与启动

需要 Java 21 和 Git。Windows 上的 Shell 工具优先使用 Git for Windows 自带的 Git Bash。

```powershell
.\gradlew.bat build
java -jar build/libs/samael-code.jar
```

在 Linux 或 macOS 上使用 `./gradlew build`。应用分发包的启动命令为 `samael-code`。

## Provider 配置

项目内可用 `.mewcode/config.local.yaml` 覆盖用户配置。`--config FILE` 或 `SAMAEL_CODE_CONFIG` 可以指定其他配置文件。已有的 `SLATE_RELAY_CONFIG` 和 `MEWCODE_CONFIG` 仍可使用。

```yaml
providers:
  - name: WB
    protocol: openai-compat
    base_url: https://wb.thesamael.dpdns.org/v1
    model: deepseek-v4.1-flash
    api_key_env: WB_API_KEY
    max_output_tokens: 8192

permission_mode: default
```

也可以改用 `api_key_file: ~/.mewcode/credentials/wb.key`，文件中存放一行密钥。两种方式选其一。`anthropic`、`openai` 和 `openai-compat` 分别对应 Messages、Responses 和 Chat Completions。

MCP 服务配置在 `mcp_servers` 中。指定 `name` 后，可用 `command` 和可选的 `args` 启动本地服务，或用 `url` 连接 HTTP 服务。

## 使用

```powershell
java -jar build/libs/samael-code.jar doctor --provider WB --probe
java -jar build/libs/samael-code.jar exec --provider WB --json -- "概括当前项目的入口和测试命令"
java -jar build/libs/samael-code.jar exec --resume SESSION_ID -- "接着检查配置模块"
```

`doctor` 默认只检查本地配置，`--probe` 会发送一条测试请求。`exec` 默认只读当前工作区，`--allow-edits` 启用文件编辑。用 `--timeout SECONDS` 指定任务运行时间上限。

在交互模式中使用 `/help` 查看命令。`/model` 显示当前 Provider，`/session list` 查看会话，`/resume` 恢复会话，`/tasks` 查看或取消后台任务，`/plan` 进入计划模式。按 Esc 停止当前轮次。

现有配置、Skill、会话和工作树数据继续使用 `.mewcode/` 目录。会话记录格式为 JSONL，长期记忆使用 `auto_memory.json`。获批的交互式 Shell 命令继承运行用户的系统权限。

## 来源

本项目在小林 coding 的 Java 课程示例基础上持续开发。

启动页可以加载本地静态 PNG。将图片存为项目或用户目录下的 `.mewcode/startup-portrait.png`，可在同目录的 `startup-portrait.properties` 用 `crop=x,y,width,height` 指定显示区域。支持带透明通道的 PNG，启动图会随终端宽高选取显示精度。发布包使用文字启动页，图片从本地配置读取。
