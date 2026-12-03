---
name: upstream-product-guide
description: 识别并采集上游（如 viphao.com / aiviphao.com）商品详情页与关联教程，按零售散客口径精简脱敏后，编排为星河商城数字商品 `digital_guide_v1` 结构化 JSON。当用户提供上游商品链接并要求复刻、提取或编排商品介绍与使用教程时使用。
---

# 上游商品详情识别与编排工作流

## 1. 目标与适用场景

当用户发来上游商品详情链接（例如 `https://aiviphao.com/item/513`），本工作流负责：
1. 识别并抓取上游商品页的标题、SKU 款式、发货格式、选品对比、使用说明、售后条款与关联教程链接；
2. 跟进抓取页内引用的站内教程文章，提炼核心操作步骤与常见报错排查，内嵌到详情中；
3. 按**零售散客口径**精简脱敏，去除上游品牌名、外链、批发门槛与上游特有付费服务；
4. 输出符合 `mall/frontend/src/digital/digital-guide.ts` 的 `digital_guide_v1` JSON，确保总长度不超过 `50000` 字符（推荐控制在 `6000–15000` 字符内）。

## 2. 执行步骤

### 第一步：抓取上游商品详情页
使用 `browser` 子代理打开目标商品链接，完整提取：
- 商品标题、价格、SKU 列表及各款式质保差异；
- 发货格式（如 `账号----密码----辅助邮箱`）；
- 核心卖点、模型/权益对比、风险提示；
- 使用教程与售后受理/不受理规则；
- 文中引用的站内帮助中心或教程 URL（如 `/user/help/article.16`）。

### 第二步：跟进提炼关联教程
若商品详情中引用了站内教程链接，继续用 `browser` 子代理访问对应教程页面：
- 仅提炼**实际操作必需的关键步骤**（3–6 步）和**高频报错速查**；
- 去掉冗余背景、广告和外部跳转链接，直接内嵌为 `steps` 和 `accordion` 积木块。

### 第三步：零售脱敏与精简改写
在编排文案前，必须执行以下清洗规则：
1. **去上游化**：删除上游站点域名（如 `viphao.com`、`aiviphao.com`）、上游店名、第三方客服微信/群号及所有站外链接。
2. **零售口径**：删除“满 100 个批发协助”、“代理价阶梯”、“付费 ¥80 过验证”等上游批发或额外收费条款；涉及人工沟通统一引导至“点击页面「联系本店客服」”。
3. **精简可读**：把冗长的平铺表格（如 15+ 条常见报错）归类合并或放入 `accordion`（可折叠排查列表），保持页面清爽。

### 第四步：编排为 `digital_guide_v1` JSON
严格遵循以下 Schema（由 [DigitalGuideView.vue](file:///Users/a1/Desktop/xinghePT/mall/frontend/src/digital/DigitalGuideView.vue) 渲染，**禁止输出原生 HTML**）：

```json
{
  "kind": "digital_guide_v1",
  "overview": {
    "title": "本页分三块，按顺序看就够了",
    "items": [
      { "anchor": "choose", "badge": "①", "label": "怎么选", "summary": "30 秒看懂权益与款式差异", "tone": "blue" },
      { "anchor": "usage", "badge": "②", "label": "怎么用", "summary": "发货格式、登录与激活步骤", "tone": "green" },
      { "anchor": "after-sales", "badge": "③", "label": "怎么售后", "summary": "质保范围、自助排查与退款规则", "tone": "red" }
    ]
  },
  "alerts": [
    {
      "tone": "warning",
      "title": "重要提示",
      "body": "精简后的核心风险提示",
      "bullets": ["补充要点 1"]
    }
  ],
  "sections": [
    {
      "id": "choose",
      "badge": "①",
      "title": "商品怎么选？",
      "subtitle": "先看清包含权益与限制，再下单",
      "tone": "blue",
      "blocks": []
    }
  ]
}
```

可用积木块类型（`blocks` 数组元素）：
- `summary_list`：`{ "type": "summary_list", "title": "...", "tone": "red|blue|green|neutral", "items": [{ "icon": "check|cross|warn|info", "text": "..." }] }`
- `callout`：`{ "type": "callout", "title": "...", "tone": "neutral|blue|green|red|warning", "paragraphs": ["..."], "bullets": ["..."] }`
- `delivery_format`：`{ "type": "delivery_format", "title": "...", "template": "账号----密码----辅助邮箱", "notes": ["..."] }`
- `steps`：`{ "type": "steps", "title": "...", "items": [{ "step": "1", "title": "...", "detail": "..." }] }`
- `table`：`{ "type": "table", "title": "...", "tone": "neutral|green|red|blue", "columns": ["列1", "列2"], "rows": [["值1", "值2"]] }`
- `accordion`：`{ "type": "accordion", "title": "...", "defaultOpenCount": 0, "items": [{ "question": "...", "answer": "..." }] }`

### 第五步：校验与交付
1. 校验 JSON 可被 `JSON.parse` 正常解析，且字符总长 `< 50000`。
2. 给出推荐的商品标题、简介（`description`，≤ 500 字）、款式建议与质保标签，以及可直接粘贴到商家后台「使用说明 / 结构化详情」文本框的完整 JSON；如用户授权，也可直接协助写入对应商品数据。
