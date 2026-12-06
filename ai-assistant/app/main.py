from datetime import datetime, timezone
from enum import Enum
from typing import Any
from uuid import uuid4

from fastapi import FastAPI, HTTPException
from pydantic import BaseModel, Field

app = FastAPI(title="Barbarg Operations Assistant", version="0.1.0")

class Contact(BaseModel):
    first_name: str = ""
    last_name: str = ""
    mobile: str = ""

class ShipmentDraft(BaseModel):
    driver_national_code: str = ""
    sender: Contact
    receiver: Contact
    vehicle: dict[str, Any] = Field(default_factory=dict)
    cargo: dict[str, Any] = Field(default_factory=dict)
    route: dict[str, Any] = Field(default_factory=dict)

class TaskStatus(str, Enum):
    VALIDATION_FAILED = "validation_failed"
    READY_FOR_CONFIRMATION = "ready_for_confirmation"

class AssistantResult(BaseModel):
    task_id: str
    status: TaskStatus
    valid: bool
    errors: list[str]
    created_at: datetime


def validate_contact(contact: Contact, role: str) -> list[str]:
    errors = []
    if not contact.first_name.strip():
        errors.append(f"{role}: نام ثبت نشده است")
    if not contact.last_name.strip():
        errors.append(f"{role}: نام خانوادگی ثبت نشده است")
    if not contact.mobile.strip():
        errors.append(f"{role}: شماره همراه ثبت نشده است")
    elif not contact.mobile.strip().replace("+", "").isdigit():
        errors.append(f"{role}: قالب شماره همراه معتبر نیست")
    return errors


def validate_draft(draft: ShipmentDraft) -> list[str]:
    errors = []
    if len(draft.driver_national_code) != 10 or not draft.driver_national_code.isdigit():
        errors.append("کد ملی راننده باید ۱۰ رقم باشد")
    errors.extend(validate_contact(draft.sender, "فرستنده"))
    errors.extend(validate_contact(draft.receiver, "گیرنده"))
    if not draft.vehicle:
        errors.append("مشخصات خودرو ثبت نشده است")
    if not draft.cargo:
        errors.append("مشخصات کالا ثبت نشده است")
    if not draft.route:
        errors.append("اطلاعات مسیر ثبت نشده است")
    return errors

@app.get("/health")
def health():
    return {"status": "online", "service": "barberg-ai-assistant"}

@app.post("/v1/shipments/validate", response_model=AssistantResult)
def validate_shipment(draft: ShipmentDraft):
    errors = validate_draft(draft)
    return AssistantResult(
        task_id=str(uuid4()),
        status=TaskStatus.VALIDATION_FAILED if errors else TaskStatus.READY_FOR_CONFIRMATION,
        valid=not errors,
        errors=errors,
        created_at=datetime.now(timezone.utc),
    )

@app.post("/v1/shipments/issue")
def issue_shipment(draft: ShipmentDraft):
    errors = validate_draft(draft)
    if errors:
        raise HTTPException(status_code=422, detail={"message": "اطلاعات باربرگ ناقص است", "errors": errors})
    # Deliberately do not claim issuance: official UTCMS integration is not yet wired.
    return {
        "status": "awaiting_official_adapter",
        "message": "اطلاعات معتبر است؛ اتصال امن به وب‌سرویس رسمی و تأیید کاربر پیش از صدور لازم است.",
        "task_id": str(uuid4()),
    }
