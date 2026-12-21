---
title: 从 Hexo 迁移的第一篇文章
summary: 用一篇示例文章体验导入中心：自动识别 summary、pubDate、标签等 Hexo 风格字段。
pubDate: 2026-03-04T08:30:00+08:00
updated: 2026-03-05 21:10:00
tags: [Java, 导入, 示例]
categories: 代码
sticky: true
---

# 从 Hexo 迁移的第一篇文章

导入中心会读取 front matter，把 `summary`、`pubDate` 这类 Hexo 字段归一化成发布台使用的 `description`、`date`；未被识别的字段（例如上面的 `sticky` 已识别，换成 `aside` 之类的字段）会原样保留在文件里。

## 它会替你做这些事

- 识别标题、摘要、日期、分类、标签
- 检查路径冲突与内容重复
- 把本地图片路径改写成图床地址
- 确认后写入草稿箱或文章库

![示例图片](../../../images/diagram-demo.png)
