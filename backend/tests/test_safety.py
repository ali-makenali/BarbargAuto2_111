from pathlib import Path

def test_default_mode_is_dry_run():
    source = Path(__file__).parents[1].joinpath("app", "config.py").read_text()
    assert 'issuance_mode: str = "dry_run"' in source
    assert "utcms_production_authorized: bool = False" in source

def test_engine_never_calls_browser_or_external_utcms():
    source = Path(__file__).parents[1].joinpath("app", "engine.py").read_text()
    assert "playwright" not in source.lower()
    assert "services2.sipaad.ir" not in source
    assert "اعتبارسنجی آزمایشی" in source
