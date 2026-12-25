# 依赖与许可核对

源码 ZIP 只放本项目的源文件、配置示例、工作流和复验记录。构建时 Maven 会下载依赖，PostgreSQL 命令行工具由本机提供。请保留源码包与自行构建的 JAR 之间的区别，后者包含第三方代码。

## 本次检查范围

- [项目 POM](../pom.xml) 直接声明 7 项。Spring Boot 的 Web、JDBC、Test 三个 Starter 为 3.5.16，Flyway Core 和 PostgreSQL 模块为 11.7.2。它们的 POM 或父 POM 标注 Apache 2.0。另核对了 Spring Boot 和 Flyway Core 的包内许可。参阅 [Spring Boot 许可](https://github.com/spring-projects/spring-boot/blob/v3.5.16/LICENSE.txt) 与 [Flyway 对应版本](https://github.com/flyway/flyway/blob/flyway-11.7.2/LICENSE.txt)。
- [H2 2.3.232](https://www.h2database.com/html/license.html) 提供 MPL 2.0 或 EPL 1.0。[PostgreSQL JDBC 42.7.11](https://github.com/pgjdbc/pgjdbc/blob/REL42.7.11/LICENSE) 是 BSD-2-Clause。另装的数据库服务端使用 [PostgreSQL License](https://www.postgresql.org/about/licence/)。
- [验证工作流](../.github/workflows/verify.yml) 引用 [checkout@v4](https://github.com/actions/checkout/blob/v4/LICENSE) 和 [setup-java@v4](https://github.com/actions/setup-java/blob/v4/LICENSE)，两者均标注 MIT。工作流声明 `contents: read`，只执行 Maven 和 H2 验证。未触发远端 CI，版本标签可以移动。
- 项目本身暂未指定开源许可证。第三方的许可仅适用于对应组件。是否授权复用本项目由作者决定，参阅 [GitHub 的仓库许可说明](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/customizing-your-repository/licensing-a-repository)。若另行分发可执行包，请先核对组件的许可证、归属、免责声明及源代码提供要求。

## 测试类路径和可执行 JAR

两次 Surefire 原始 XML 的 `java.class.path` 包含相同的 72 个 JAR。按本次构建结果核对 `BOOT-INF/lib` 内的 38 个 JAR，其中 37 个与测试类路径同名文件的 SHA-256 相同，另一个是打包时加入的 Spring Boot Jarmode Tools。合计 73 个不同文件。下表的“仅测试类路径”指没有作为单独 JAR 出现在 `BOOT-INF/lib`，不等于 Maven 的 test 作用域。

声明按本机缓存中的 POM 或父 POM 记录，打包工具按包内 LICENSE 记录。多项声明原样并列，具体适用方式以对应文件为准。未穷尽嵌入组件、构建插件及其传递依赖，未执行漏洞库扫描。此表不能替代法律审查或安全认证。

| 文件 | 出现位置 | 许可声明 | 核对来源 |
| --- | --- | --- | --- |
| `accessors-smart-2.5.2.jar` | 仅测试类路径 | The Apache Software License, Version 2.0 | `accessors-smart-2.5.2.pom` |
| `android-json-0.0.20131108.vaadin1.jar` | 仅测试类路径 | Apache License 2.0 | `android-json-0.0.20131108.vaadin1.pom` |
| `apiguardian-api-1.1.2.jar` | 仅测试类路径 | The Apache License, Version 2.0 | `apiguardian-api-1.1.2.pom` |
| `asm-9.7.1.jar` | 仅测试类路径 | BSD-3-Clause | `asm-9.7.1.pom` |
| `assertj-core-3.27.7.jar` | 仅测试类路径 | Apache-2.0 | `assertj-core-3.27.7.pom` |
| `awaitility-4.2.2.jar` | 仅测试类路径 | Apache 2.0 | `awaitility-parent-4.2.2.pom` |
| `byte-buddy-1.17.8.jar` | 仅测试类路径 | Apache License, Version 2.0 | `byte-buddy-parent-1.17.8.pom` |
| `byte-buddy-agent-1.17.8.jar` | 仅测试类路径 | Apache License, Version 2.0 | `byte-buddy-parent-1.17.8.pom` |
| `flyway-core-11.7.2.jar` | 两者 | Apache License, Version 2.0 | `flyway-parent-11.7.2.pom` |
| `flyway-database-postgresql-11.7.2.jar` | 两者 | Apache License, Version 2.0 | `flyway-parent-11.7.2.pom` |
| `h2-2.3.232.jar` | 两者 | MPL 2.0 / EPL 1.0 | `h2-2.3.232.pom` |
| `hamcrest-3.0.jar` | 仅测试类路径 | BSD-3-Clause | `hamcrest-3.0.pom` |
| `HikariCP-6.3.3.jar` | 两者 | The Apache Software License, Version 2.0 | `HikariCP-6.3.3.pom` |
| `jackson-annotations-2.21.jar` | 两者 | The Apache Software License, Version 2.0 | `jackson-annotations-2.21.pom` |
| `jackson-core-2.21.4.jar` | 两者 | The Apache Software License, Version 2.0 | `jackson-core-2.21.4.pom` |
| `jackson-databind-2.21.4.jar` | 两者 | The Apache Software License, Version 2.0 | `jackson-databind-2.21.4.pom` |
| `jackson-dataformat-toml-2.21.4.jar` | 两者 | The Apache Software License, Version 2.0 | `jackson-dataformat-toml-2.21.4.pom` |
| `jackson-datatype-jdk8-2.21.4.jar` | 两者 | The Apache Software License, Version 2.0 | `jackson-base-2.21.4.pom` |
| `jackson-datatype-jsr310-2.21.4.jar` | 两者 | The Apache Software License, Version 2.0 | `jackson-base-2.21.4.pom` |
| `jackson-module-parameter-names-2.21.4.jar` | 两者 | The Apache Software License, Version 2.0 | `jackson-base-2.21.4.pom` |
| `jakarta.activation-api-2.1.4.jar` | 仅测试类路径 | EDL 1.0 | `jakarta.activation-api-2.1.4.pom` |
| `jakarta.annotation-api-2.1.1.jar` | 两者 | EPL 2.0 / GPL2 w/ CPE | `jakarta.annotation-api-2.1.1.pom` |
| `jakarta.xml.bind-api-4.0.5.jar` | 仅测试类路径 | Eclipse Distribution License - v 1.0 | `jakarta.xml.bind-api-parent-4.0.5.pom` |
| `json-path-2.9.0.jar` | 仅测试类路径 | The Apache Software License, Version 2.0 | `json-path-2.9.0.pom` |
| `json-smart-2.5.2.jar` | 仅测试类路径 | The Apache Software License, Version 2.0 | `json-smart-2.5.2.pom` |
| `jsonassert-1.5.3.jar` | 仅测试类路径 | The Apache Software License, Version 2.0 | `jsonassert-1.5.3.pom` |
| `jul-to-slf4j-2.0.18.jar` | 两者 | MIT | `slf4j-bom-2.0.18.pom` |
| `junit-jupiter-5.12.2.jar` | 仅测试类路径 | Eclipse Public License v2.0 | `junit-jupiter-5.12.2.pom` |
| `junit-jupiter-api-5.12.2.jar` | 仅测试类路径 | Eclipse Public License v2.0 | `junit-jupiter-api-5.12.2.pom` |
| `junit-jupiter-engine-5.12.2.jar` | 仅测试类路径 | Eclipse Public License v2.0 | `junit-jupiter-engine-5.12.2.pom` |
| `junit-jupiter-params-5.12.2.jar` | 仅测试类路径 | Eclipse Public License v2.0 | `junit-jupiter-params-5.12.2.pom` |
| `junit-platform-commons-1.12.2.jar` | 仅测试类路径 | Eclipse Public License v2.0 | `junit-platform-commons-1.12.2.pom` |
| `junit-platform-engine-1.12.2.jar` | 仅测试类路径 | Eclipse Public License v2.0 | `junit-platform-engine-1.12.2.pom` |
| `log4j-api-2.24.3.jar` | 两者 | Apache-2.0 | `log4j-api-2.24.3.pom` |
| `log4j-to-slf4j-2.24.3.jar` | 两者 | Apache-2.0 | `log4j-to-slf4j-2.24.3.pom` |
| `logback-classic-1.5.34.jar` | 两者 | EPL-2.0 / LGPL-2.1-only | `logback-parent-1.5.34.pom` |
| `logback-core-1.5.34.jar` | 两者 | EPL-2.0 / LGPL-2.1-only | `logback-parent-1.5.34.pom` |
| `micrometer-commons-1.15.12.jar` | 两者 | The Apache Software License, Version 2.0 | `micrometer-commons-1.15.12.pom` |
| `micrometer-observation-1.15.12.jar` | 两者 | The Apache Software License, Version 2.0 | `micrometer-observation-1.15.12.pom` |
| `mockito-core-5.17.0.jar` | 仅测试类路径 | MIT | `mockito-core-5.17.0.pom` |
| `mockito-junit-jupiter-5.17.0.jar` | 仅测试类路径 | MIT | `mockito-junit-jupiter-5.17.0.pom` |
| `objenesis-3.3.jar` | 仅测试类路径 | Apache License, Version 2.0 | `objenesis-parent-3.3.pom` |
| `opentest4j-1.3.0.jar` | 仅测试类路径 | The Apache License, Version 2.0 | `opentest4j-1.3.0.pom` |
| `postgresql-42.7.11.jar` | 两者 | BSD-2-Clause | `postgresql-42.7.11.pom` |
| `slf4j-api-2.0.18.jar` | 两者 | MIT | `slf4j-bom-2.0.18.pom` |
| `snakeyaml-2.4.jar` | 两者 | Apache License, Version 2.0 | `snakeyaml-2.4.pom` |
| `spring-aop-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-aop-6.2.19.pom` |
| `spring-beans-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-beans-6.2.19.pom` |
| `spring-boot-3.5.16.jar` | 两者 | Apache License, Version 2.0 | `spring-boot-3.5.16.pom` |
| `spring-boot-autoconfigure-3.5.16.jar` | 两者 | Apache License, Version 2.0 | `spring-boot-autoconfigure-3.5.16.pom` |
| `spring-boot-jarmode-tools-3.5.16.jar` | 仅打包 | Apache License, Version 2.0 | `META-INF/LICENSE.txt` |
| `spring-boot-starter-3.5.16.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-boot-starter-3.5.16.pom` |
| `spring-boot-starter-jdbc-3.5.16.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-boot-starter-jdbc-3.5.16.pom` |
| `spring-boot-starter-json-3.5.16.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-boot-starter-json-3.5.16.pom` |
| `spring-boot-starter-logging-3.5.16.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-boot-starter-logging-3.5.16.pom` |
| `spring-boot-starter-test-3.5.16.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-boot-starter-test-3.5.16.pom` |
| `spring-boot-starter-tomcat-3.5.16.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-boot-starter-tomcat-3.5.16.pom` |
| `spring-boot-starter-web-3.5.16.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-boot-starter-web-3.5.16.pom` |
| `spring-boot-test-3.5.16.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-boot-test-3.5.16.pom` |
| `spring-boot-test-autoconfigure-3.5.16.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-boot-test-autoconfigure-3.5.16.pom` |
| `spring-context-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-context-6.2.19.pom` |
| `spring-core-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-core-6.2.19.pom` |
| `spring-expression-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-expression-6.2.19.pom` |
| `spring-jcl-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-jcl-6.2.19.pom` |
| `spring-jdbc-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-jdbc-6.2.19.pom` |
| `spring-test-6.2.19.jar` | 仅测试类路径 | Apache License, Version 2.0 | `spring-test-6.2.19.pom` |
| `spring-tx-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-tx-6.2.19.pom` |
| `spring-web-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-web-6.2.19.pom` |
| `spring-webmvc-6.2.19.jar` | 两者 | Apache License, Version 2.0 | `spring-webmvc-6.2.19.pom` |
| `tomcat-embed-core-10.1.55.jar` | 两者 | Apache License, Version 2.0 | `tomcat-embed-core-10.1.55.pom` |
| `tomcat-embed-el-10.1.55.jar` | 两者 | Apache License, Version 2.0 | `tomcat-embed-el-10.1.55.pom` |
| `tomcat-embed-websocket-10.1.55.jar` | 两者 | Apache License, Version 2.0 | `tomcat-embed-websocket-10.1.55.pom` |
| `xmlunit-core-2.10.4.jar` | 仅测试类路径 | The Apache Software License, Version 2.0 | `xmlunit-parent-2.10.4.pom` |
