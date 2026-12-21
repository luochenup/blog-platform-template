---
title: Hexo 的 asset_img 与 more 标记
date: 2026-06-01 09:00:00
categories: [随笔]
type: story
---

这是摘要部分，Hexo 的 more 标记之前的内容会被优先提取为摘要。

<!-- more -->

正文从这里开始。下面的 asset_img 标签会转成标准 Markdown 图片：

{% asset_img cover-demo.png "封面配图" %}

其余 Hexo 标签（如代码块高亮参数）会原样保留并给出提示。
