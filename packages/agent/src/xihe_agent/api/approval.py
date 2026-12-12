"""Approval respond/pending/status routes.

Status codes are part of the contract: 409 for a conflicting decision, 410 for
an expired request, 404 for an unknown one.
"""

from fastapi import APIRouter, Depends, HTTPException, Request

from xihe_agent.api.shared import verify_api_token
from xihe_agent.app_state import approval_tool

router = APIRouter()


@router.post("/internal/v1/agent/approval/respond", dependencies=[Depends(verify_api_token)])
async def approval_respond(request: Request):
    data = await request.json()
    request_id = data.get("requestId", "")
    approved = data.get("approved", False)
    # Optional rejection feedback is forwarded to the blocked tool.
    raw_feedback = data.get("feedback")
    feedback = raw_feedback if isinstance(raw_feedback, str) and raw_feedback else None
    status, decision = approval_tool.resolve_approval_status(request_id, bool(approved), feedback)
    if status in {"accepted", "already_decided"}:
        return {
            "status": status,
            "requestId": request_id,
            "approved": decision,
        }
    if status == "conflict":
        raise HTTPException(status_code=409, detail=f"Approval decision conflict: {request_id}")
    if status == "expired":
        raise HTTPException(status_code=410, detail=f"Approval request expired: {request_id}")
    raise HTTPException(status_code=404, detail=f"No pending approval: {request_id}")


@router.get("/internal/v1/agent/approval/pending", dependencies=[Depends(verify_api_token)])
async def approval_pending():
    return {"pending": approval_tool.get_pending()}


@router.get("/internal/v1/agent/approval/{request_id}", dependencies=[Depends(verify_api_token)])
async def approval_status(request_id: str):
    status = approval_tool.get_approval_status(request_id)
    if status is None:
        raise HTTPException(status_code=404, detail=f"Approval request not found: {request_id}")
    return status
