## 快速开始

1. **配置 JDK 21**：本系统基于 Spring Boot 4，最低要求 Java 21。安装后运行 `java -version` 确认版本为 21 或更高。

2. **下载模型**：进入 `sdlc-agent` 目录，执行模型下载脚本（默认下载中文 embedding 模型 `bge-small-zh-v1.5`，走国内镜像，含 LFS 指针校验）：

   ```bash
   cd sdlc-agent
   ./setup-models.sh
   ```

   如需英文模型（`all-MiniLM-L6-v2`，用于对比测试），可追加 `--all`。

3. **启动应用**：先通过环境变量注入 API Key（不要写进配置文件），再启动。服务默认监听 `18080` 端口：

   ```bash
   export OPENAI_API_KEY=<你的 API Key>
   cd sdlc-agent
   mvn spring-boot:run
   ```

   启动后访问 `http://localhost:18080`。
