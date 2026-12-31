import hashlib
from datetime import datetime, timezone
from sqlalchemy import select
from sqlalchemy.exc import IntegrityError
from .config import settings
from .database import SessionLocal
from .models import CargoLoad, Driver, Issuance, Vehicle

def run_due_loads() -> dict:
    """Safe scheduler: only simulates. It never calls UTCMS or a browser."""
    if settings.issuance_mode != "dry_run" or settings.utcms_production_authorized:
        return {"processed": 0, "mode": "blocked", "detail": "Production provider is not implemented in this release."}
    db = SessionLocal()
    processed = 0
    try:
        loads = db.scalars(
            select(CargoLoad).where(
                CargoLoad.active.is_(True),
                CargoLoad.approved_by_manager.is_(True)
            )
        ).all()
        for load in loads:
            driver = db.get(Driver, load.driver_id)
            vehicle = db.get(Vehicle, load.vehicle_id)
            if not driver or not driver.active or not vehicle or not vehicle.active:
                continue
            if vehicle.driver_id != driver.id or load.weight_tons <= 0 or load.weight_tons > vehicle.capacity_tons:
                continue
            raw = f"{load.id}:{load.driver_id}:{load.vehicle_id}:{load.planned_at.isoformat()}"
            dedupe = hashlib.sha256(raw.encode()).hexdigest()
            if db.scalar(select(Issuance.id).where(Issuance.dedupe_key == dedupe)):
                continue
            db.add(Issuance(
                load_id=load.id,
                dedupe_key=dedupe,
                status="SIMULATED",
                provider="sandbox",
                result_message="اعتبارسنجی آزمایشی انجام شد؛ هیچ درخواستی به سامانه رسمی ارسال نشد."
            ))
            try:
                db.commit()
                processed += 1
            except IntegrityError:
                db.rollback()
        return {"processed": processed, "mode": "dry_run", "at": datetime.now(timezone.utc).isoformat()}
    finally:
        db.close()
