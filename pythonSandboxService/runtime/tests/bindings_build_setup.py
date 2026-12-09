# Shared test setup (NOT a test module — no ``test_`` prefix, never collected).
#
# Method identity now lives in alphafrog_finance.metrics; generated bindings
# are no longer required to import or call the public metric functions.

def ensure_generated_bindings():
    """Kept as a no-op for leftover test imports."""
    return
