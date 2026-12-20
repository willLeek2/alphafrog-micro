"""让 ``python -m trials`` 可以直接运行试验命令行。

工作目录必须在 pythonSandboxService/（也就是本包的父目录），这样 ``trials``
才能被当作包导入。真正的参数解析与执行流程见 trials.run_trial.main。
"""

from trials.run_trial import main

raise SystemExit(main())
