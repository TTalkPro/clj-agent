# compaction：`drop-oldest` 会把**这一轮用户的原话**丢掉 —— 要一个保护谓词

- 来自：chartroom（观澜），clj-agent-client **1.1.1**（`im.ttalk.agent.filter.compaction`）
- 严重度：🟡 长循环里答非所问（模型看不到用户这一轮到底要什么）
- 日期：2026-12-15

## 现象

观澜 BE-01（designs/88 §2.5）起轮内压缩挂了摘要器；但摘要失败 / 没得摘时退回 `drop-oldest`，它的地板只护
「开头的 system + 紧跟其后的摘要消息」（`drop-floor`）。一轮里模型连读三十份文件那种长循环：

```
[system] [摘要] [user：这一轮的原话] [assistant 调用] [tool 结果] … ×30
```

越线后 `drop-oldest` 从地板之后按安全段往前丢 —— 第一刀就是 `[user：这一轮的原话]`。之后的请求里只剩工具来回，
模型不知道用户要的是什么（观澜判据：读 30 份文件后问「刚才要你做什么」，答不上）。

`find-safe-cut` 走摘要那条路时，这条 user 会被卷进摘要素材（摘要器提示词写得好时还在，但只剩转述）。

## 期望

`compaction-filter` 收一个可选的保护谓词，`drop-oldest` / `find-safe-cut` 都不动被保护的消息（它留在原位，前后照常切）：

```clojure
(compaction/compaction-filter
  :budget {...}
  :protect? (fn [msg idx msgs] ...))   ; 缺省 nil = 现状
```

或者更窄的一个开关 `:keep-last-user? true`：最后一条（非提醒、非摘要的）user 消息永远保留。观澜用后者就够。

Keelson 当年的 `KeepUserMessages` 是同一件事（R-01「不做」清单里写着没搬）。

## 观澜现在怎么办

不改库、不 fork：轮内摘要器用结构化提示词（「目标与要求」一节必写），摘要那条路上用户原话的要点能留下；
退回 `drop-oldest` 那条路上仍会丢 —— 等这里有了开关再接。

## 处理（2026-12-15，clj-agent [Unreleased]，未发版）

✅ 已修，两种都给了：

```clojure
(compaction/compaction-filter :budget {...} :summarizer s
                              :keep-last-user? true          ; 观澜要的
                              :protect? (fn [message] ...))  ; 一般形式，与上取并
```

- 丢最老：被丢那段里被护的消息不丢，按原次序钉在地板之后（之后不再参与丢）；工具调用与结果照常成对丢。
- 摘要：被摘那段里被护的消息原样钉在摘要之后；摘要缓存记 `:pinned`，下一次请求命中缓存照样带上。
- 「最后一条用户消息」⛔ 算摘要消息、⛔ 算 `<system-reminder>`。缺省都关 = 旧行为。
- 判据 `compaction_test`：drop-oldest-protect-test / summary-pins-protected-test /
  keep-last-user-filter-test（有 / 没有摘要器两路，第二次请求走缓存仍看得见原话）/ keep-last-user-off-by-default-test。
- 签名比提议的简单：`:protect?` 只收消息本身（⛔ idx / msgs）—— 需要位置信息的护法用 `:keep-last-user?` 这类开关加。

观澜升级到带它的版本后，`run/filters.clj` 的 compaction-filter 加 `:keep-last-user? true` 即可。
