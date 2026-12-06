import unittest

from local.omnivoice_infer import resolve_device


class OmniVoiceDeviceTests(unittest.TestCase):
    def test_auto_selects_available_accelerator(self):
        for mps, cuda, expected in ((True, False, 'mps'), (False, True, 'cuda:0'), (False, False, 'cpu')):
            with self.subTest(mps=mps, cuda=cuda):
                self.assertEqual(expected, resolve_device('auto', mps_available=mps, cuda_available=cuda))

    def test_explicit_device_and_cpu_fallback(self):
        self.assertEqual('cpu', resolve_device('cpu', mps_available=True, cuda_available=False))
        self.assertEqual('mps', resolve_device('mps', mps_available=True, cuda_available=False))
        self.assertEqual('cuda:1', resolve_device('cuda:1', mps_available=False, cuda_available=True))
        for requested in ('mps', 'cuda:0'):
            with self.subTest(requested=requested):
                self.assertEqual('cpu', resolve_device(requested, mps_available=False, cuda_available=False))
