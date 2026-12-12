# TODO（2026-12-11 整理）

- [x] **`run-detached!` 也在调用线程上发起 `chat-async`**：与 `start-run!` 同一类问题（见 `feedbacks/2026-12-10-chartroom-start-run-runs-inline.md`；
      `start-run!` / `resume-run!` 已在 645d0fa 修）。`run-detached!` 返回值本来就是 future、不占槽位 / 锁，影响小；但模型 / store 的 deferred
      提前完成时整轮仍会跑在调用线程上（CopilotKit `/suggest` 的请求线程被占一整轮）。修法同 645d0fa：发起丢到虚拟线程（⛔ 经 `async/vthread`，
      判据要换掉它来制造竞态），判据照 `runtime-test/start-run-returns-off-caller-thread-test`。
- [x] 观澜（chartroom）已升 0.10.471 并删掉自己的绕法 `off-caller-filter`，复测通过（subagent_test 同一 JVM 300 遍 0 卡）⇒ 反馈 README 那一行已补「报方已复测」。
