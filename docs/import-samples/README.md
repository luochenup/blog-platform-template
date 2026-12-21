# 导入示例包 · Import Samples

这些文件用来体验「博客发布台 → 导入」：

| 文件 | 体验点 |
| --- | --- |
| `content/posts/2026/hello-import.md` | Hexo 风格 front matter（`summary` / `pubDate` / `sticky`）与多余 H1 的清理 |
| `content/posts/2026/2026-05-20-obsidian-note.md` | Obsidian 双链 `[[…]]`、`![[…]]` 图片嵌入、`%%注释%%`，以及从文件名推断日期 |
| `content/posts/2026/hexo-assets.md` | `<!-- more -->` 摘要、`{% asset_img %}` 标签；`type: story` 归档为随笔 |
| `guide.html` | HTML → Markdown 转换（忽略导航/脚本，提取标题与描述） |
| `plain-text.txt` | TXT 首行作标题 |
| `images/*.png` | 配套本地图片（单独选择，或用下面的 ZIP 一次导入） |

## 快速体验

1. 打开 `/admin/import`。
2. 直接拖入整个 `import-samples` 目录（或只选其中的 md / html / txt / png 文件）。
3. 勾选「分析并预览」，在第二步检查自动推断的标题、日期、路径和图片匹配结果。
4. 导入草稿箱 → 打开草稿检查 → 「发布到文章库」。

`import-samples.zip` 是同一套内容的打包版本，直接拖入 ZIP 即可；ZIP 内的 `content/posts/…` 目录会自动映射成文章 ID。

> 这些只是示例，导入前请确认目标工作区与冲突策略。
