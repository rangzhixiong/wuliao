# 第三方组件与素材

本项目自身代码以 MIT 许可发布（见 `LICENSE`）。仓库里还带了下面这些第三方内容，各自遵循原有许可：

| 组件 | 位置 | 许可 / 说明 |
|---|---|---|
| ZXing core 3.5.3 | `lib/zxing-core-3.5.3.jar` | Apache License 2.0（二维码生成与解码），https://github.com/zxing/zxing |
| jsQR | `pc-node/web/jsQR.js` | Apache License 2.0（纯 JS 二维码解码，浏览器端兜底），https://github.com/cozmo/jsQR |
| org.json 20240303 | `lib/json-20240303.jar` | JSON License（"The Software shall be used for Good, not Evil."），仅桌面单测使用，https://github.com/stleary/JSON-java |
| BIP-39 英文词表 | `pc-node/words.txt` | BIP-39（2048 个英文单词）词表，用于 6 词短语；来自 BIP-0039 规范 |
| 界面截图 | `docs/screenshots/` | 本项目自己的「无聊」App 截图 |

说明：

- `anzuo-app/build.sh`、`pc-node/build.sh` 直接引用上面两个 jar；替换成同版本 jar 不会影响构建。
- 除此之外的代码（加密、DHT、Bencode、G.711、协议、界面等）都是项目自写的，没有其它第三方依赖。
