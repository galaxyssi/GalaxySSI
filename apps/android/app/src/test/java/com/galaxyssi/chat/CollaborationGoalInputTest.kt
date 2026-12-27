package com.galaxyssi.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CollaborationGoalInputTest {
    @Test fun automaticIsTheSafeFallback() {
        assertEquals(CollaborationInputMode.AUTO, CollaborationInputMode.stored(null))
        assertEquals(CollaborationInputMode.AUTO, CollaborationInputMode.stored("obsolete"))
        for (mode in CollaborationInputMode.entries) assertEquals(mode, CollaborationInputMode.stored(mode.name))
    }

    @Test fun plainRequestsAndExplicitModes() {
        assertEquals(CollaborationInputMode.GUIDED, CollaborationInputMode.requested("我们一起定方案，规划一次旅行"))
        assertEquals(CollaborationInputMode.AUTO, CollaborationInputMode.requested("请用智能托管分析预算"))
        assertEquals(CollaborationInputMode.AUTO, CollaborationInputMode.requested("用决策委员会比较方案，不要超出预算"))
        assertEquals(CollaborationInputMode.DELEGATED, CollaborationInputMode.requested("请使用决策委员会，全权委托"))
        assertEquals(CollaborationInputMode.AUTO, CollaborationInputMode.requested("帮我比较两个选项，请用决策议会"))
        assertEquals(CollaborationInputMode.AUTO, CollaborationInputMode.requested("Please use the decision council to compare these bids"))
    }

    @Test fun ordinaryChatExamplesAndControlsDoNotOpenTheGoalEditor() {
        listOf("你好", "不要使用决策委员会", "什么是智能托管？", "全权委托是什么意思", "翻译：一起定方案",
            "请解释“使用决策议会”", "“全权委托”", "Stop", "/team stop", "/goal 智能托管", "继续",
            "What is a decision council?", "Do not use a decision council", "请用决策委员会" + "a".repeat(4000))
            .forEach { assertNull(it, CollaborationInputMode.requested(it)) }
    }
}
