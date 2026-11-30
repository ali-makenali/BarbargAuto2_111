from datetime import datetime, timezone
from sqlalchemy import Boolean, DateTime, Float, ForeignKey, Integer, String, Text, UniqueConstraint
from sqlalchemy.orm import Mapped, mapped_column, relationship
from .database import Base

def utcnow():
    return datetime.now(timezone.utc)

class Driver(Base):
    __tablename__ = "drivers"
    id: Mapped[int] = mapped_column(primary_key=True)
    full_name: Mapped[str] = mapped_column(String(160))
    national_code: Mapped[str] = mapped_column(String(10), unique=True, index=True)
    mobile: Mapped[str] = mapped_column(String(20), default="")
    active: Mapped[bool] = mapped_column(Boolean, default=True)
    credential_ciphertext: Mapped[str | None] = mapped_column(Text, nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)

class Vehicle(Base):
    __tablename__ = "vehicles"
    id: Mapped[int] = mapped_column(primary_key=True)
    plate: Mapped[str] = mapped_column(String(32), unique=True, index=True)
    vehicle_type: Mapped[str] = mapped_column(String(80))
    capacity_tons: Mapped[float] = mapped_column(Float, default=0)
    owner_name: Mapped[str] = mapped_column(String(160), default="")
    driver_id: Mapped[int | None] = mapped_column(ForeignKey("drivers.id"), nullable=True)
    active: Mapped[bool] = mapped_column(Boolean, default=True)
    driver = relationship("Driver")

class CargoLoad(Base):
    __tablename__ = "cargo_loads"
    id: Mapped[int] = mapped_column(primary_key=True)
    driver_id: Mapped[int] = mapped_column(ForeignKey("drivers.id"))
    vehicle_id: Mapped[int] = mapped_column(ForeignKey("vehicles.id"))
    origin: Mapped[str] = mapped_column(String(240))
    destination: Mapped[str] = mapped_column(String(240))
    goods_type: Mapped[str] = mapped_column(String(160))
    weight_tons: Mapped[float] = mapped_column(Float)
    sender_name: Mapped[str] = mapped_column(String(160), default="")
    receiver_name: Mapped[str] = mapped_column(String(160), default="")
    planned_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    approved_by_manager: Mapped[bool] = mapped_column(Boolean, default=False)
    active: Mapped[bool] = mapped_column(Boolean, default=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    driver = relationship("Driver")
    vehicle = relationship("Vehicle")

class Issuance(Base):
    __tablename__ = "issuances"
    __table_args__ = (UniqueConstraint("dedupe_key", name="uq_issuance_dedupe_key"),)
    id: Mapped[int] = mapped_column(primary_key=True)
    load_id: Mapped[int] = mapped_column(ForeignKey("cargo_loads.id"))
    dedupe_key: Mapped[str] = mapped_column(String(64), index=True)
    status: Mapped[str] = mapped_column(String(24), default="PENDING")
    trace_code: Mapped[str | None] = mapped_column(String(120), nullable=True)
    result_message: Mapped[str] = mapped_column(Text, default="")
    provider: Mapped[str] = mapped_column(String(40), default="sandbox")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    load = relationship("CargoLoad")

class RuntimeSetting(Base):
    __tablename__ = "runtime_settings"
    key: Mapped[str] = mapped_column(String(80), primary_key=True)
    value: Mapped[str] = mapped_column(String(300))
