package com.lhstack.tools.llm.provider

/** 已打开的模型流未完成，不能将其当作成功或猜测可执行的工具调用。 */
internal class ModelStreamProtocolException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
