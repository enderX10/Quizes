"""Start of the ready-made Linux program, which needs no Python. Build it with pi/build_linux.sh."""
import os
import sys

# Quizzes, themes and settings are kept next to the program.
os.environ.setdefault('QUIZES_DATA', os.path.dirname(os.path.abspath(sys.executable)))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))

import app  # noqa: E402

app.main()
