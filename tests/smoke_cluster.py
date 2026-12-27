"""Reuse only resources explicitly placed on a class's shared ExitStack."""
from contextlib import ExitStack
from types import SimpleNamespace
import unittest


def share_cluster(case):
    """Only opt in tests which leave prices, limits, processes and deadlines alone."""
    case.share_cluster = True
    return case


class SharedLast(unittest.TestLoader):
    def getTestCaseNames(self, cls):
        def order(name):
            method = getattr(cls, name)
            return method.__code__.co_firstlineno if getattr(method, "share_cluster", False) else 0

        return sorted(super().getTestCaseNames(cls), key=order)


class ClusterCase:
    """Cases run sequentially within a file. Sharing ends on any failed case or topology change."""
    @classmethod
    def close_shared(cls):
        previous = cls.__dict__.get("_live_services")
        if previous is not None:
            cls._live_services = None
            previous.stack.close()

    def can_reuse(self, previous):
        return True

    def run(self, result=None):
        result = result or self.defaultTestResult()
        cls = type(self)
        self.shared = getattr(getattr(self, self._testMethodName), "share_cluster", False)
        previous = cls.__dict__.get("_live_services")
        if previous and (not self.shared or not self.can_reuse(previous)):
            cls.close_shared()
            previous = None
        self.reusing = previous is not None
        self.cluster = previous or SimpleNamespace(stack=ExitStack())
        before = len(result.errors) + len(result.failures)
        try:
            super().run(result)
        except BaseException as error:
            cls._live_services = None
            self.cluster.stack.__exit__(type(error), error, error.__traceback__)
            raise
        failures = result.errors + result.failures
        if len(failures) > before:
            cls._live_services = None
            error = AssertionError(f"{self.id()} failed")
            try:
                self.keep_failure(result, failures[-1][1])
            finally:
                self.cluster.stack.__exit__(type(error), error, None)
        elif not self.shared:
            self.cluster.stack.close()
        elif not self.reusing:
            cls._live_services = self.cluster
            # Registered after the optional template, so services stop before PG.
            cls.addClassCleanup(cls.close_shared)
        return result

    def keep_failure(self, result, trace):
        pass
