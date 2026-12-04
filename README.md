# Java TCP 多房间聊天系统

使用 JDK 21 标准库实现命令行聊天客户端和并发服务器。登录后默认进入 `lobby`，用户可新建或加入房间、查看房间列表、向当前房间发送消息。会话与房间状态驻留内存，聊天消息实时转发。

## 编译和运行

在工程根目录执行。PowerShell：

```powershell
java -version
javac -version
New-Item -ItemType Directory -Force build | Out-Null
$javaSources = (Get-ChildItem src,tests -Recurse -Filter '*.java').FullName
javac -encoding UTF-8 -d build $javaSources
```

在 Bash 中可用 `mkdir -p build` 和 `javac -encoding UTF-8 -d build $(find src tests -name '*.java')` 编译。

打开一个终端启动服务器，再打开两个终端，分别在同一路径启动客户端：

```text
java -cp build edu.course.chat.ServerMain
java -cp build edu.course.chat.ClientMain
```

服务器默认监听 `127.0.0.1:5050`。可以在服务器和客户端命令后分别提供监听地址或目标地址及端口。可信局域网内演示时，服务端使用实验机的局域网 IP 运行，客户端使用同一地址和端口，按本机网络设置放行对应的 TCP 入站连接。服务端端口参数还支持 `0`，实际端口以启动行的第三列为准。客户端控制台支持中文等多字节正文，重定向的标准输入使用 UTF-8。

## 两端演示

1. 客户端 A 输入 `/login alice`，B 输入 `/login bob`。两端都进入 `lobby`。
2. A 和 B 分别输入 `/join lab`。A 输入 `你好，实验组！`，两端均显示 `[lab] alice: 你好，实验组！`。
3. A 输入 `/rooms`，显示 `Rooms: lab,lobby`。
4. B 输入 `/join lobby` 切回大厅，A 再发送一条消息，B 保持当前房间且不显示该消息。
5. A 输入 `/quit` 后，B 再输入 `/rooms`，只显示 `Rooms: lobby`。B 输入 `/quit` 结束。

客户端用 `/help` 查看命令。普通输入即发送消息，`//` 可发送以斜杠开头的正文。服务器终端按 Ctrl+C 停止服务。

## 协议

应用层数据使用 UTF-8，帧尾为 LF，也接受 CRLF。下表的 `\t` 指一个制表符。成功接纳连接后先发送 `READY`。

| 客户端帧 | 服务端帧 | 说明 |
| --- | --- | --- |
| `LOGIN\tname` | `OK\tLOGIN\tname` | 昵称唯一，成功后进入大厅。 |
| `JOIN\troom` | `OK\tJOIN\troom` | 切换房间，按需创建。 |
| `SAY\ttext` | `MSG\troom\tname\ttext` | 向发送时的同房成员广播，包括发送者。 |
| `LIST` | `ROOMS\troom1,room2` | 房间名按字典序排列，含大厅。 |
| `QUIT` | `BYE` | 确认后结束连接，登录前也可执行。 |

昵称和房名为 1 至 24 个英文字母、数字、下划线或连字符，区分大小写。消息须含非空白字符，最多 500 个 Unicode 码点，禁止 ISO 控制字符。单帧上限 4096 字节，帧尾不计入上限。

命令和业务错误分别使用 `BAD_COMMAND`、`LOGIN_REQUIRED`、`ALREADY_LOGGED_IN`、`NAME_TAKEN`、`INVALID_NAME`、`INVALID_ROOM` 与 `INVALID_MESSAGE`，连接可继续使用。帧过长或 UTF-8 不合法时尝试回传 `LINE_TOO_LONG` 或 `INVALID_UTF8` 后关连接。所有错误帧统一以 `ERR\t` 开头。连接达到 64 个时，新连接收到 `ERR\tSERVER_FULL` 后关闭。

## 测试和性能测量

编译应用和测试后，在工程根目录执行：

```text
java -cp build edu.course.chat.ChatIntegrationTest
java -cp build edu.course.chat.ChatBenchmark
```

测试通过本机回环地址启动独立的服务端 JVM，服务端自动分配测试端口。集成测试覆盖登录、房间路由、报文拆分、帧限制、连接上限和客户端命令。性能程序在 1 和 8 客户端场景下，每个客户端预热 50 条、测量 200 条。每次收到本端回显后等待 5 ms 再发下一条。程序记录发送到本端收到广播的往返时延，同时校验同房扇出。发送速率按本场景的测量间隔计算，包含发送间隔。测试规格见 `spec/java-chat-acceptance/SKILL.md`，参考运行日志位于 `evidence/`，额外的队列溢出诊断见 `evidence/overflow-diagnostic.txt`。

## 源码结构

- `ServerMain` 解析启动参数、运行服务器并处理关闭。
- `ChatServer` 管理连接、用户和房间，在状态锁内更新成员关系及消息入队。每个会话由两个虚拟线程读写。每个会话的有界输出队列最多保留 128 个待发帧，队列满则断开该连接。Socket 写入由单独线程在状态锁外处理。
- `Protocol` 负责 UTF-8 帧的读写、边界和字段校验。
- `ClientMain` 负责命令翻译、发送与持续接收。

系统使用明文 TCP 和会话内昵称，适用于本机或可信局域网课程演示。运行期间没有聊天历史持久化，空闲连接会占用接入名额，实际性能受测试机器和网络条件影响。