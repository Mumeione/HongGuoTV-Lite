# tools/diag

开发期诊断工具。不参与 APK 构建，不随应用分发。

## 现行签名向量（V5）

现行签名（F13 / medusa / helios / gorgon 与播放 V5）的测试向量由上游参考实现直接提供，
不再由本仓库脚本生成：

| 文件 | 内容 | 谁在用 |
| --- | --- | --- |
| `core/src/test/resources/protocol/v5/f13_v5.txt` | x-medusa field 13 的 16 分支 digest | `V5SigningTest` |
| `core/src/test/resources/protocol/v5/medusa_v5.tsv` | x-medusa 整包 | `V5SigningTest` |
| `core/src/test/resources/protocol/v5/headers_v5.tsv` | x-gorgon / x-helios | `V5SigningTest` |

来源：**openhongguo** 0.4.2 的 `internal/protocol/sign/testdata/`（Apache-2.0，见根 `NOTICE.md`），
由真实 SDK 在模拟器里产出。上游更新时直接替换这三份文件，`:core:test` 会逐条比对；
`SignerTest` / `EndpointSigningTest` 等请求组装测试以它们为底层基准。

## signing-oracle.cjs（旧 drpys 参考实现，历史工具）

`signing-oracle.cjs` 生成的是旧 drpys 参考实现（GPL-3.0）的
`hash / gorgon / helios / medusa` 套件。2026-12-30 V5 签名重建后，
`core/src/test/resources/signing.json` 与旧套件比对已删除，现行测试不读取它的产出。

```sh
node tools/diag/signing-oracle.cjs --source /path/to/hongguo.cjs
```

**参考实现不随本仓库分发。** 它是 drpys 的 `spider/js/红果果[短].js`（GPL-3.0），
见根目录 `NOTICE.md`。脚本只读取它、不修改它，通过 `vm` 取出其中的函数。

| 文件 | 内容 | 谁在用 |
| --- | --- | --- |
| `core/src/test/resources/signing.json` | 旧套件 12 组：hash / gorgon / helios / medusa | 无（历史对照；运行脚本才会写入，不要提交） |
| `tools/diag/signing.provenance.json` | 旧参考实现的 sha256（不含时间戳，重跑不产生 diff） | 人看 |

### 注意

- 输出是确定性的：固定了 `Date.now` 与 `Math.random`，时间戳采用显式小端写入，
  同一份参考实现每次产出一致。若重跑后 `signing.json` 大面积变化，
  先比对 `signing.provenance.json` 的 sha256，确认参考实现本身是否被改过。
- 只生成 hash branch 0 的向量：`sign()` 会调整 `_rticket` 直到落在 branch 0。
  参考实现若只吐出别的 branch，说明它的输入构造变了，需要同步调整脚本。
- 参数值里刻意保留了一个非 ASCII 值（`app_name=短剧阅读`），用于验证
  `Signer.encode` 与 JS `encodeURIComponent` 的编码口径一致——两者在 `*`、`_`、`-`、`.` 上
  的处理必须相同，否则 query 与签名对不上。
- 现行 V5 签名与取流不用这个脚本核对，直接用上一节的三份向量。
