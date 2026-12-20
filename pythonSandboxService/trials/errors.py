"""试验专用异常类型（整个 trials 包内只在此定义一次）。

这里只有两个异常，分层如下：

- TrialError：试验流程自身可预期的错误，例如命令行参数组合不对、试验配置读取
  失败、提供方名称不存在。这类异常的消息是人工整理好的中文，绝不含地址、口令、
  数据库连接串，因此允许原样输出给使用者（见 raw_record.safe_error）。
- TrialEnvironmentError：试验环境守卫失败，例如缺少 ``--confirm-trial-only``
  确认标记、输出目录不在结果根目录内、输出目录在代码仓库里、未检测到试验环境
  标记。它继承 TrialError，上层可以按同一类捕获，但语义上专门表示"守卫拦截，
  什么都不该被执行"。

为什么单独建一个小文件：trial_params、trial_env、providers、report、run_trial
等多个模块都要引用这两个异常；如果放在 raw_record 里，会让"记录模块"变成公共
依赖，进口方向变乱。独立小文件最简单，也方便检查"只定义一次"这条纪律。
"""


class TrialError(Exception):
    """试验流程内可预期的错误，消息为人工整理的中文，可安全输出。"""


class TrialEnvironmentError(TrialError):
    """试验环境守卫失败：条件不满足时拒绝执行，消息固定为中文且不含敏感内容。"""
