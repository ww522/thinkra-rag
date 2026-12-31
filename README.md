# Thinkra RAG · 文档结构与引用定位

检索命中一句话时，怎样取回它所属的段落，又避免把旧版文档的引用指向新版正文？这个 Java 21 模块展示 Thinkra 知识库在文档入库阶段如何处理这两个问题。

## 运行实验

准备 JDK 21 和 Maven 3.9，在仓库根目录运行。首次构建需下载依赖，无需模型密钥、向量数据库或外部文档。

```sh
mvn test
mvn package
```

[映射测试](src/test/java/io/github/ww522/thinkra/structure/DocumentStructureMapperTest.java) 可直接作为调用示例。运行单个实验时使用以下命令。

```sh
mvn "-Dtest=DocumentStructureMapperTest#deterministicImmutableAndScoped" test
```

该实验给一个虚构的操作手册构造子片段引用。知识库、源版本、索引代次和父子 ID 全部匹配时能取回父段落。逐项替换其中的值，结果应为空。

## 阅读路径

1. [文档解析](src/main/java/io/github/ww522/thinkra) 支持纯文本、Markdown、PDF 文本层与 DOCX 正文表格。保留物理页码或表格位置。PDF 物理页不等同于语义章节，扫描页没有 OCR。
2. [分块](src/main/java/io/github/ww522/thinkra/chunking) 识别 Markdown 标题和代码围栏，按字符和 token 预算拆分。偏移使用 Java 字符串的 UTF-16 下标。
3. [映射器](src/main/java/io/github/ww522/thinkra/structure/DocumentStructureMapper.java) 保存引用和原文区间，验证定位信息。超过整篇文档的预算时明确报错。
4. [版本身份](src/main/java/io/github/ww522/thinkra/structure/StructureIdentity.java) 将源版本与索引代次分开。改变子片段策略或向量模型时可以保留源版本。

## 代码来源和边界

原应用从课程工程起步。本仓库仅提取后续独立开发的文档解析、分块、结构映射和测试，调整包名并移除 Spring 应用适配。PDF 和 DOCX 样例由测试在内存中生成。未分发课程底座、原始语料、评测集、线上配置及应用历史。

交付物是可嵌入的库，不包含智能体对话服务、向量检索和前端。测试覆盖结构与引用一致性，未评估模型回答质量。

解析使用 Apache PDFBox 和 Apache POI，分词使用 JTokkit，序列化使用 Jackson，测试使用 JUnit Jupiter 和 AssertJ。版本见 [pom.xml](pom.xml)，依赖由 Maven 获取，版权与许可归各自项目。
