import unittest

from stage3.call_store import CallStore


class CallStoreTests(unittest.TestCase):
    def test_create_and_transition(self):
        store = CallStore()
        call = store.create("AI 助手", 45, call_id="c1", agent_session_id="s1", now=100)
        self.assertEqual("created", call.status)
        self.assertEqual(145, call.expiresAt)
        store.transition("c1", "ringing")
        store.transition("c1", "answered")
        self.assertEqual("answered", store.get("c1").status)

    def test_expiry_is_idempotent(self):
        store = CallStore()
        store.create("AI", 10, call_id="c1", now=100)
        store.transition("c1", "ringing")
        self.assertEqual(["c1"], [call.callId for call in store.expire(now=110)])
        self.assertEqual([], store.expire(now=111))
        self.assertEqual("ended", store.get("c1").status)

    def test_terminal_call_stays_terminal(self):
        store = CallStore()
        store.create("AI", 10, call_id="c1", now=100)
        store.transition("c1", "failed", "network")
        store.transition("c1", "connected")
        self.assertEqual("failed", store.get("c1").status)


if __name__ == "__main__":
    unittest.main()
