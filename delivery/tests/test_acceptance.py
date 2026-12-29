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

from delivery.coordinator import Blocked, Coordinator
from delivery.tests.test_coordinator import MemoryGit, MemoryNotion, STORY


class FinishHoldTests(unittest.TestCase):
    def setUp(self):
        self.git, self.notion = MemoryGit(), MemoryNotion()
        self.c = Coordinator(self.git, self.notion)
        self.c.claim(STORY, 'owner-A')
        self.pr = self.c.publish(STORY, 'owner-A', 'Feature', 'Synthetic')
        self.git.human_merge(self.pr['number'])

    def test_device_hold_preserves_page_and_returns_receipt(self):
        original = self.notion.acceptance_snapshot
        def held(page_id):
            snapshot = original(page_id)
            snapshot['decisions']['device']['decision'] = 'blocked'
            return snapshot
        self.notion.acceptance_snapshot = held
        before = deepcopy(self.notion.page)
        result = self.c.finish(STORY, 'owner-A', self.pr['number'])
        self.assertFalse(result['completed'])
        self.assertEqual(result['holds'][0]['criterion'], 'device')
        self.assertEqual(before, self.notion.page)
        again = self.c.finish(STORY, 'owner-A', self.pr['number'])
        self.assertEqual(result['receipt_id'], again['receipt_id'])

    def test_no_conditional_authority_requires_owner(self):
        self.notion.finish_if_current = None
        before = deepcopy(self.notion.page)
        result = self.c.finish(STORY, 'owner-A', self.pr['number'])
        self.assertFalse(result['completed'])
        self.assertEqual(before, self.notion.page)

    def test_concurrent_hold_is_not_overwritten(self):
        def changed(page_id, snapshot, page, receipt):
            self.notion.page['status'] = 'Blocked'
            raise Blocked('Concurrent change')
        self.notion.finish_if_current = changed
        with self.assertRaises(Blocked):
            self.c.finish(STORY, 'owner-A', self.pr['number'])
        self.assertEqual(self.notion.page['status'], 'Blocked')

    def test_completed_wording_correction_is_noop(self):
        self.c.finish(STORY, 'owner-A', self.pr['number'])
        before = deepcopy(self.notion.page)
        result = self.c.finish(STORY, 'owner-A', self.pr['number'])
        self.assertTrue(result['already_done'])
        self.assertEqual(before, self.notion.page)
