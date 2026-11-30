from pydantic_settings import BaseSettings, SettingsConfigDict

class Settings(BaseSettings):
    app_env: str = "development"
    admin_api_token: str = "change-me"
    database_url: str = "sqlite:///./barbarg_dev.db"
    scheduler_enabled: bool = True
    scheduler_interval_minutes: int = 60
    issuance_mode: str = "dry_run"
    utcms_production_authorized: bool = False
    fernet_key: str = ""
    telegram_bot_token: str = ""
    telegram_chat_id: str = ""
    telegram_webhook_secret: str = ""

    model_config = SettingsConfigDict(env_file=".env", extra="ignore")

settings = Settings()
