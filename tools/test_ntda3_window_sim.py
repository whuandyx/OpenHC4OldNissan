import unittest

from ntda3_window_sim import Display


class DisplayTest(unittest.TestCase):
    def setUp(self):
        self.now = 100
        self.display = Display(lambda: self.now)

    def test_late_signal_restores_without_new_edge(self):
        d = self.display
        self.assertTrue(d.start())
        self.now += 59
        d.signal = True
        self.assertFalse(d.visible())
        self.now += 1
        self.assertTrue(d.visible())
        self.assertIsNone(d.deadline)

    def test_replay_two_observed_episodes_and_retry(self):
        d = self.display
        d.start()
        for offset, active in [(0, True), (.2, True), (7.14, False),
                               (9.44, True), (25.17, False)]:
            self.now = 100 + offset
            d.signal = active
            self.assertFalse(d.visible())
            self.assertFalse(d.start())
            self.assertEqual(d.deadline, 160)
        self.now = 160
        self.assertFalse(d.visible())
        d.signal = True
        self.assertTrue(d.visible())

    def test_never_hide_existing_preview(self):
        self.display.signal = True
        self.assertFalse(self.display.start())
        self.assertTrue(self.display.visible())

    def test_cancel_disconnect_and_restart(self):
        for reason in ("停止", "失联", "状态过期"):
            d = Display()
            d.start()
            d.signal = True
            d.cancel(reason)
            self.assertTrue(d.visible())
        self.display.start()
        fresh = Display()
        fresh.signal = True
        self.assertTrue(fresh.visible())


if __name__ == "__main__":
    unittest.main()
