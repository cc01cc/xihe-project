# Agent payload entry point (PyInstaller).
# Keep the import chain and call shape fixed: cold-start measurements (p50 4.00 s onedir) stay
# comparable, and `xihe_agent.main` must stay imported as a named hidden import in the generated spec.
import uvicorn
from xihe_agent.main import app, AGENT_HOST, AGENT_PORT
uvicorn.run(app, host=AGENT_HOST, port=AGENT_PORT)
