"""Real loopback checks for the shared verification Provider's physical lifetime."""
from http.client import HTTPConnection
from pathlib import Path
import sys
import tempfile
import threading
import unittest
from urllib.parse import urlparse


_SCRIPT_DIRECTORY = str(Path(__file__).resolve().parent)
sys.path.insert(0, _SCRIPT_DIRECTORY)
try:
    import verify_managed_application as subject
finally:
    sys.path.remove(_SCRIPT_DIRECTORY)


class HeldProvider(subject.Provider):
    def __init__(self, evidence, fail_after_release):
        self.entered = threading.Event()
        self.release = threading.Event()
        self.handler = None
        self.fail_after_release = fail_after_release
        super().__init__(evidence, "loopback-test-credential")

    def respond(self, _raw):
        self.handler = threading.current_thread()
        self.entered.set()
        if not self.release.wait(5):
            raise RuntimeError("fixture-request-release-timeout")
        if self.fail_after_release:
            raise RuntimeError("fixture-late-handler-failure")
        return b"data: [DONE]\n\n"


class ManagedProviderLifecycleTest(unittest.TestCase):
    def exchange_and_close(self, hold_until_close, fail_after_release):
        with tempfile.TemporaryDirectory(prefix="longo-provider-lifecycle-") as temporary:
            provider = HeldProvider(Path(temporary), fail_after_release)
            if not hold_until_close:
                provider.release.set()
            responses, request_errors, close_errors, close_observations = [], [], [], []
            close_done = threading.Event()

            def request():
                target = urlparse(provider.uri)
                connection = HTTPConnection(target.hostname, target.port, timeout=3)
                try:
                    connection.request("POST", target.path + "/chat/completions", b"{}",
                                       {"Authorization": "Bearer loopback-test-credential",
                                        "Connection": "close", "Content-Type": "application/json"})
                    response = connection.getresponse()
                    responses.append((response.status, response.read()))
                except BaseException as failure:
                    request_errors.append(failure)
                finally:
                    connection.close()

            def close():
                try:
                    provider.close()
                    close_observations.append({
                        "handlerAlive": provider.handler is not None and provider.handler.is_alive(),
                        "failures": list(provider.failures),
                    })
                except BaseException as failure:
                    close_errors.append(failure)
                finally:
                    close_done.set()

            client = threading.Thread(target=request, name="fixture-http-client", daemon=True)
            closer = threading.Thread(target=close, name="fixture-provider-close", daemon=True)
            close_started = False
            returned_before_release = False
            try:
                client.start()
                self.assertTrue(provider.entered.wait(3), "The real HTTP handler never entered")
                if not hold_until_close:
                    client.join(3)
                    self.assertFalse(client.is_alive(), "The normal response did not finish")
                    provider.handler.join(3)
                    self.assertFalse(provider.handler.is_alive(), "The normal handler did not exit")
                closer.start()
                close_started = True
                provider.thread.join(3)
                self.assertFalse(provider.thread.is_alive(), "The listener did not stop")
                if hold_until_close:
                    returned_before_release = close_done.wait(.5)
                provider.release.set()
            finally:
                provider.release.set()
                if not close_started:
                    closer.start()
                client.join(3)
                closer.join(3)
                if provider.handler is not None:
                    provider.handler.join(3)
            self.assertFalse(client.is_alive(), "Owned request client remained alive")
            self.assertFalse(closer.is_alive(), "Provider close remained alive after release")
            self.assertIsNotNone(provider.handler)
            self.assertFalse(provider.handler.is_alive(), "Owned HTTP handler remained alive")
            self.assertEqual([], request_errors)
            self.assertEqual([], close_errors)
            self.assertEqual(1, len(close_observations))
            return returned_before_release, close_observations[0], responses

    def test_close_waits_for_accepted_handler_and_observes_late_failure(self):
        early, closed, responses = self.exchange_and_close(True, True)
        self.assertFalse(early, "Provider.close confirmed while its accepted handler was held: " + repr(closed))
        self.assertFalse(closed["handlerAlive"])
        self.assertEqual(["RuntimeError:fixture-late-handler-failure"], closed["failures"])
        self.assertEqual(500, responses[0][0])

    def test_completed_response_closes_without_oracle_failures(self):
        early, closed, responses = self.exchange_and_close(False, False)
        self.assertFalse(early)
        self.assertFalse(closed["handlerAlive"])
        self.assertEqual([], closed["failures"])
        self.assertEqual([(200, b"data: [DONE]\n\n")], responses)


if __name__ == "__main__":
    unittest.main()
