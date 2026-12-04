from contextlib import asynccontextmanager
from pathlib import Path
from secrets import compare_digest
from datetime import datetime
from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field
from sqlalchemy import select, func
from sqlalchemy.orm import Session
from apscheduler.schedulers.background import BackgroundScheduler
from .config import settings
from .database import Base, engine, get_db
from .models import CargoLoad, Driver, Issuance, RuntimeSetting, Vehicle
from .security import require_admin
from .engine import run_due_loads
from .telegram import send_telegram_reply

scheduler = BackgroundScheduler(timezone="Asia/Tehran")

@asynccontextmanager
async def lifespan(app: FastAPI):
    Base.metadata.create_all(bind=engine)
    if settings.scheduler_enabled:
        scheduler.add_job(run_due_loads, "interval", minutes=max(5, settings.scheduler_interval_minutes), id="dry-run-issuance", replace_existing=True)
        scheduler.start()
    yield
    if scheduler.running:
        scheduler.shutdown(wait=False)

app = FastAPI(title="سامانه مدیریت باربرگ", version="0.1.0", lifespan=lifespan)

class DriverIn(BaseModel):
    full_name: str = Field(min_length=2, max_length=160)
    national_code: str = Field(pattern=r"^[0-9]{10}$")
    mobile: str = Field(default="", max_length=20)
    active: bool = True

class VehicleIn(BaseModel):
    plate: str = Field(min_length=3, max_length=32)
    vehicle_type: str
    capacity_tons: float = Field(gt=0)
    owner_name: str = ""
    driver_id: int | None = None
    active: bool = True

class LoadIn(BaseModel):
    driver_id: int
    vehicle_id: int
    origin: str
    destination: str
    goods_type: str
    weight_tons: float = Field(gt=0)
    sender_name: str = ""
    receiver_name: str = ""
    planned_at: datetime
    approved_by_manager: bool = False
    active: bool = True

def _driver(d):
    return {"id": d.id, "full_name": d.full_name, "national_code": d.national_code, "mobile": d.mobile, "active": d.active}

def _vehicle(v):
    return {"id": v.id, "plate": v.plate, "vehicle_type": v.vehicle_type, "capacity_tons": v.capacity_tons, "owner_name": v.owner_name, "driver_id": v.driver_id, "active": v.active}

def _load(x):
    return {"id": x.id, "driver_id": x.driver_id, "vehicle_id": x.vehicle_id, "origin": x.origin, "destination": x.destination, "goods_type": x.goods_type, "weight_tons": x.weight_tons, "planned_at": x.planned_at.isoformat(), "approved_by_manager": x.approved_by_manager, "active": x.active}

@app.get("/health")
def health():
    return {"ok": True, "mode": settings.issuance_mode, "production_provider": "not_configured"}

@app.get("/dashboard", dependencies=[Depends(require_admin)])
def dashboard(db: Session = Depends(get_db)):
    return {
        "drivers": db.scalar(select(func.count()).select_from(Driver)) or 0,
        "vehicles": db.scalar(select(func.count()).select_from(Vehicle)) or 0,
        "loads": db.scalar(select(func.count()).select_from(CargoLoad)) or 0,
        "successful": db.scalar(select(func.count()).select_from(Issuance).where(Issuance.status == "ISSUED")) or 0,
        "simulated": db.scalar(select(func.count()).select_from(Issuance).where(Issuance.status == "SIMULATED")) or 0,
        "failed": db.scalar(select(func.count()).select_from(Issuance).where(Issuance.status == "FAILED")) or 0,
        "next_run_interval_minutes": settings.scheduler_interval_minutes,
        "mode": settings.issuance_mode
    }

@app.get("/drivers", dependencies=[Depends(require_admin)])
def list_drivers(db: Session = Depends(get_db)):
    return [_driver(x) for x in db.scalars(select(Driver).order_by(Driver.id.desc())).all()]

@app.post("/drivers", dependencies=[Depends(require_admin)])
def create_driver(data: DriverIn, db: Session = Depends(get_db)):
    if db.scalar(select(Driver).where(Driver.national_code == data.national_code)):
        raise HTTPException(409, "راننده با این کد ملی ثبت شده است")
    item = Driver(**data.model_dump())
    db.add(item); db.commit(); db.refresh(item)
    return _driver(item)

@app.put("/drivers/{driver_id}", dependencies=[Depends(require_admin)])
def update_driver(driver_id: int, data: DriverIn, db: Session = Depends(get_db)):
    item = db.get(Driver, driver_id)
    if not item: raise HTTPException(404, "راننده پیدا نشد")
    for key, value in data.model_dump().items(): setattr(item, key, value)
    db.commit(); db.refresh(item)
    return _driver(item)

@app.get("/vehicles", dependencies=[Depends(require_admin)])
def list_vehicles(db: Session = Depends(get_db)):
    return [_vehicle(x) for x in db.scalars(select(Vehicle).order_by(Vehicle.id.desc())).all()]

@app.post("/vehicles", dependencies=[Depends(require_admin)])
def create_vehicle(data: VehicleIn, db: Session = Depends(get_db)):
    if data.driver_id and not db.get(Driver, data.driver_id): raise HTTPException(404, "راننده پیدا نشد")
    if db.scalar(select(Vehicle).where(Vehicle.plate == data.plate)): raise HTTPException(409, "پلاک تکراری است")
    item = Vehicle(**data.model_dump()); db.add(item); db.commit(); db.refresh(item)
    return _vehicle(item)

@app.put("/vehicles/{vehicle_id}", dependencies=[Depends(require_admin)])
def update_vehicle(vehicle_id: int, data: VehicleIn, db: Session = Depends(get_db)):
    item = db.get(Vehicle, vehicle_id)
    if not item: raise HTTPException(404, "خودرو پیدا نشد")
    if data.driver_id and not db.get(Driver, data.driver_id): raise HTTPException(404, "راننده پیدا نشد")
    for key, value in data.model_dump().items(): setattr(item, key, value)
    db.commit(); db.refresh(item)
    return _vehicle(item)

@app.get("/loads", dependencies=[Depends(require_admin)])
def list_loads(db: Session = Depends(get_db)):
    return [_load(x) for x in db.scalars(select(CargoLoad).order_by(CargoLoad.id.desc())).all()]

@app.post("/loads", dependencies=[Depends(require_admin)])
def create_load(data: LoadIn, db: Session = Depends(get_db)):
    driver, vehicle = db.get(Driver, data.driver_id), db.get(Vehicle, data.vehicle_id)
    if not driver or not vehicle: raise HTTPException(404, "راننده یا خودرو پیدا نشد")
    if vehicle.driver_id != driver.id: raise HTTPException(409, "ارتباط راننده و خودرو با اطلاعات ثبت‌شده مطابقت ندارد")
    if data.weight_tons > vehicle.capacity_tons: raise HTTPException(422, "وزن بار از ظرفیت خودرو بیشتر است")
    item = CargoLoad(**data.model_dump()); db.add(item); db.commit(); db.refresh(item)
    return _load(item)

@app.post("/loads/{load_id}/approve", dependencies=[Depends(require_admin)])
def approve_load(load_id: int, db: Session = Depends(get_db)):
    item = db.get(CargoLoad, load_id)
    if not item: raise HTTPException(404, "بار پیدا نشد")
    item.approved_by_manager = True; db.commit()
    return {"ok": True, "approved_by_manager": True}

@app.get("/issuances", dependencies=[Depends(require_admin)])
def list_issuances(db: Session = Depends(get_db)):
    rows = db.scalars(select(Issuance).order_by(Issuance.id.desc()).limit(250)).all()
    return [{"id": x.id, "load_id": x.load_id, "status": x.status, "trace_code": x.trace_code, "provider": x.provider, "message": x.result_message, "created_at": x.created_at.isoformat()} for x in rows]

@app.post("/scheduler/run-now", dependencies=[Depends(require_admin)])
def run_now():
    return run_due_loads()

@app.post("/scheduler/pause", dependencies=[Depends(require_admin)])
def pause_scheduler(db: Session = Depends(get_db)):
    if scheduler.running: scheduler.pause()
    db.merge(RuntimeSetting(key="scheduler_paused", value="true")); db.commit()
    return {"paused": True}

@app.post("/scheduler/resume", dependencies=[Depends(require_admin)])
def resume_scheduler(db: Session = Depends(get_db)):
    if scheduler.running: scheduler.resume()
    db.merge(RuntimeSetting(key="scheduler_paused", value="false")); db.commit()
    return {"paused": False}


@app.get("/ui")
def dashboard_ui():
    return FileResponse(Path(__file__).parent / "static" / "dashboard.html")

@app.post("/telegram/webhook")
async def telegram_webhook(request: Request):
    secret = settings.telegram_webhook_secret
    supplied = request.headers.get("X-Telegram-Bot-Api-Secret-Token", "")
    if not secret or not compare_digest(secret, supplied):
        raise HTTPException(status_code=403, detail="forbidden")
    update = await request.json()
    message = update.get("message") or {}
    chat = message.get("chat") or {}
    chat_id = str(chat.get("id", ""))
    if not settings.telegram_chat_id or chat_id != settings.telegram_chat_id:
        return {"ok": True}
    command = (message.get("text") or "").strip().split(" ", 1)[0].lower()
    if command == "/status":
        db = next(get_db())
        try:
            drivers = db.scalar(select(func.count()).select_from(Driver)) or 0
            vehicles = db.scalar(select(func.count()).select_from(Vehicle)) or 0
            loads = db.scalar(select(func.count()).select_from(CargoLoad)) or 0
            simulated = db.scalar(select(func.count()).select_from(Issuance).where(Issuance.status == "SIMULATED")) or 0
            reply = f"وضعیت باربرگ آزمایشی\nراننده: {drivers}\nخودرو: {vehicles}\nبار: {loads}\nشبیه‌سازی: {simulated}\nحالت: {settings.issuance_mode}"
        finally:
            db.close()
    elif command == "/pause":
        if scheduler.running:
            scheduler.pause()
        reply = "زمان‌بندی متوقف شد."
    elif command == "/resume":
        if scheduler.running:
            scheduler.resume()
        reply = "زمان‌بندی ادامه یافت."
    elif command == "/run":
        result = run_due_loads()
        reply = f"اجرای آزمایشی تمام شد: {result}"
    else:
        reply = "دستورات: /status ، /pause ، /resume ، /run (فقط آزمایشی)"
    await send_telegram_reply(chat_id, reply)
    return {"ok": True}
