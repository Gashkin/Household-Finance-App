"""Acceptance assessment for delivery. Decisions must come from an authorised owner source.

The Notion API adapter cannot establish conditional writes or authenticate individual
criterion decisions. It therefore cannot automatically mark a story Done.
"""
import hashlib
import json


def receipt_id(receipt):
    identity = [receipt[k] for k in ('work_id', 'pr', 'merge_sha', 'main_sha')]
    return hashlib.sha256(json.dumps(identity, separators=(',', ':')).encode()).hexdigest()


def assess(criteria, decisions, context):
    """Assess explicit requirements against independently authorised decisions.

    criteria maps ID to required role (None means applicability must be decided).
    decisions are supplied by a trusted authority adapter, never inferred from prose.
    """
    holds = []
    if not isinstance(criteria, dict) or not criteria:
        return [{'criterion': 'requirements', 'role': 'owner', 'reason': 'Missing criteria inventory'}]
    if not isinstance(decisions, dict):
        decisions = {}
    for key, role in criteria.items():
        decision = decisions.get(key)
        reason = None
        if not isinstance(role, str) or not role.strip():
            reason = 'Unknown required authority'
        elif not isinstance(decision, dict):
            reason = 'Missing decision'
        elif decision.get('authority') != role or decision.get('authorised') is not True:
            reason = 'Decision authority unverified'
        elif decision.get('context') != context:
            reason = 'Stale or mismatched decision'
        elif not isinstance(decision.get('evidence'), str) or not decision['evidence'].strip():
            reason = 'Missing evidence or rationale'
        elif decision.get('applicable') is False and decision.get('decision') == 'not_applicable':
            pass
        elif decision.get('applicable') is not True or decision.get('decision') != 'accepted':
            reason = 'Outstanding or conflicting decision'
        if reason:
            holds.append({'criterion': key, 'role': role or 'owner', 'reason': reason})
    return holds


def proposed_receipt(receipt):
    return {'id': receipt_id(receipt), 'integration': receipt}


def reconcile_receipt(existing, receipt):
    """Return a proposal without mutating existing evidence; repeat is a no-op."""
    proposal = proposed_receipt(receipt)
    if any(isinstance(item, dict) and item.get('id') == proposal['id'] for item in existing):
        return list(existing)
    return [*existing, proposal]
