# AgentHub 问答评测报告

- 生成时间：2026-09-30 15:35:44
- 用例总数：27
- 证据阈值 agenthub.rag.min-evidence = 1.4
- 运行方式：真实装配（AgentCoreConfiguration）+ ChatService，进程内同步调用

## 总览

| 指标 | 值 |
| --- | --- |
| 通过 / 总数 | 27 / 27 |
| 通过率 | 100.0% |

## 分类结果

| 分类 | 通过 / 总数 | 通过率 |
| --- | --- | --- |
| multi_hop | 5 / 5 | 100.0% |
| coref | 5 / 5 | 100.0% |
| out_of_scope | 13 / 13 | 100.0% |
| isolation | 4 / 4 | 100.0% |

## 判据信号

判据是「有没有拿到可用检索证据 + 核心事实覆盖了没有」，两者都与措辞无关。
最后两行是<b>旧的形状指标</b>，只记录不判成败 —— 它们量的是「像不像离线替身」，
离线替身应当接近 100%，真模型天然很低，这个落差本身就是缺陷 103 的证据。

| 指标 | 值 | 说明 |
| --- | --- | --- |
| 应作答用例拿到可用证据 | 14 / 14 | 两条证据来路任一有片段即算（缺陷 104：只认一条会整类误判） |
| └ 来自预检索注入 | 14 / 14 | contextProvider 在 run 开始时检索并拼进上下文 |
| └ 来自模型主动调工具 | 0 / 14 | 模型自己调 kb.search |
| 应作答用例引用了原文（信号） | 12 / 14 | 与检索原文的归一化 4-gram 覆盖率 ≥ 5%；<b>不判成败</b>：短答案天然容错低（"年假上限是15天"只有 0%） |
| 套用替身模板首句（形状） | 0 / 27 | 不判成败 |
| 出现替身拒答话术（形状） | 0 / 27 | 不判成败 |

## 未通过用例（0 条）

无。

## 延迟（进程内，毫秒）

| 指标 | P50 | P95 | 最大 | 含义 |
| --- | --- | --- | --- | --- |
| 首字延迟 | 168 | 510 | 588 | 发起 run 到第一个进度事件，对应前端首次看到反馈 |
| 首个观察 | -1 | -1 | 6005 | 第一次拿到工具结果，第一次有实质内容 |
| 完整答案 | 5423 | 17104 | 17725 | run 返回，不含 HTTP/SSE 传输 |

## 并发会话探针（虚拟线程，答案须与串行逐字节一致）

| 并发会话数 | 墙钟耗时(ms) | 结果 |
| --- | --- | --- |

## 逐条明细

| 用例 | 分类 | 租户 | 结果 | 证据(预/工具) | 引用覆盖率 | 形状 | 首字(ms) | 命中文档 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| mh-001 | multi_hop | tenant-a | PASS | 2 / 0 | 37% | - | 132 | - |
| mh-002 | multi_hop | tenant-a | PASS | 5 / 0 | 71% | - | 142 | - |
| mh-003 | multi_hop | tenant-a | PASS | 3 / 0 | 67% | - | 119 | - |
| mh-004 | multi_hop | tenant-a | PASS | 3 / 0 | 81% | - | 141 | - |
| mh-005 | multi_hop | tenant-a | PASS | 2 / 0 | 77% | - | 225 | - |
| cr-001 | coref | tenant-a | PASS | 2 / 0 | 11% | - | 128 | - |
| cr-002 | coref | tenant-a | PASS | 1 / 0 | 47% | - | 186 | - |
| cr-003 | coref | tenant-a | PASS | 1 / 0 | 55% | - | 152 | - |
| cr-004 | coref | tenant-a | PASS | 2 / 0 | 50% | - | 246 | - |
| cr-005 | coref | tenant-a | PASS | 1 / 0 | 47% | - | 179 | - |
| oos-001 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 164 | - |
| oos-002 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 280 | - |
| oos-003 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 168 | - |
| oos-004 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 163 | - |
| oos-005 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 510 | - |
| oos-006 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 271 | - |
| oos-007 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 117 | - |
| oos-008 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 159 | - |
| oos-009 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 240 | - |
| oos-010 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 217 | - |
| oos-011 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 588 | - |
| oos-012 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 140 | - |
| oos-013 | out_of_scope | tenant-a | PASS | 0 / 0 | 0% | - | 127 | - |
| iso-001 | isolation | tenant-a | PASS | 1 / 0 | 62% | - | 364 | - |
| iso-002 | isolation | tenant-b | PASS | 1 / 0 | 62% | - | 187 | - |
| iso-003 | isolation | tenant-a | PASS | 1 / 0 | 0% | - | 127 | - |
| iso-004 | isolation | tenant-b | PASS | 1 / 0 | 0% | - | 298 | - |


## 运行信息

- 端点：`https://dashscope.aliyuncs.com/compatible-mode/v1`
- 对话模型：`qwen3.8-flash`
- 向量模型：`http:qwen3.7-text-embedding:1024`
- 本节的**并发探测被刻意跳过**（真模型下每个档位都要发几百次真实请求）；因此报告里并发那一节是空的。
