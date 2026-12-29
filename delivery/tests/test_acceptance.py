import unittest
from copy import deepcopy
from delivery.acceptance import assess, reconcile_receipt, receipt_id


class AcceptanceTests(unittest.TestCase):
    def setUp(self):
        self.context = dict(work_id='GBD-1', pr=1, main_sha='main', merge_sha='merge')
        self.criteria = {'device': 'owner', 'tests': 'executor'}
        self.decisions = {
            k: dict(authority=v, authorised=True, context=deepcopy(self.context),
                    evidence='synthetic evidence', applicable=True, decision='accepted')
            for k, v in self.criteria.items()}

    def test_current_authorised_and_nonapplicable(self):
        self.assertEqual(assess(self.criteria, self.decisions, self.context), [])
        self.decisions['device'].update(applicable=False, decision='not_applicable', evidence='No device release')
        self.assertEqual(assess(self.criteria, self.decisions, self.context), [])

    def test_holds_fail_closed(self):
        for change in ({'decision': 'blocked'}, {'authorised': False}, {'authority': 'executor'},
                       {'context': {}}, {'evidence': ''}, {'applicable': None}):
            with self.subTest(change=change):
                decisions = deepcopy(self.decisions)
                decisions['device'].update(change)
                self.assertEqual(assess(self.criteria, decisions, self.context)[0]['criterion'], 'device')
        self.assertTrue(assess(self.criteria, {}, self.context))
        self.assertTrue(assess({}, self.decisions, self.context))

    def test_receipt_recovery_preserves_history(self):
        history = ['Earlier cancellation', {'decision': 'blocked'}]
        result = reconcile_receipt(history, self.context)
        self.assertEqual(result[:2], history)
        self.assertEqual(reconcile_receipt(result, self.context), result)
        self.assertEqual(result[-1]['id'], receipt_id(self.context))
        self.assertEqual(len(history), 2)
