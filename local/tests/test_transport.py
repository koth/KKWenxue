import unittest
from unittest.mock import Mock, patch

from local.launcher import Transport


class TransportTests(unittest.TestCase):
    def setUp(self):
        self.transport = Transport("user@host", 17860, 17860, "/state")
        self.addCleanup(self.transport.close)

    def test_cli_checks_health_after_ssh_master_accepts_forward(self):
        transport = self.transport
        process = Mock()
        process.wait.return_value = process.poll.return_value = 0
        with patch.object(transport, "credential"), \
             patch.object(transport, "listening", side_effect=[False, True]), \
             patch.object(transport, "verify", return_value=True) as verify, \
             patch("local.launcher.subprocess.Popen", return_value=process):
            self.assertTrue(transport.start(background=False))
        verify.assert_called_once()
        self.assertTrue(transport.online)
        self.assertIsNone(transport.process)
        self.assertIsNone(transport.thread)
        process.stderr.close.assert_called_once()

    def test_failed_forward_does_not_mark_cli_online(self):
        transport = self.transport
        process = Mock()
        process.wait.return_value = process.poll.return_value = 255
        process.stderr.read.return_value = "Permission denied"
        with patch.object(transport, "credential"), \
             patch.object(transport, "listening", return_value=False), \
             patch("local.launcher.subprocess.Popen", return_value=process):
            with self.assertRaisesRegex(RuntimeError, "认证被拒绝"):
                transport.start(background=False)
        self.assertFalse(transport.online)
