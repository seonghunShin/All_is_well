"""Prepare a local SQLite copy of the teammate database for Spring Boot."""

import argparse
from contextlib import closing
import os
from pathlib import Path
import sqlite3
from tempfile import NamedTemporaryFile


EXPECTED_COLUMNS = {
    "users": {
        "id", "email", "name", "password_hash", "role", "status",
        "created_at", "last_login_at",
    },
    "sessions": {"token_hash", "user_id", "created_at", "expires_at"},
}


def validate_database(database: sqlite3.Connection) -> None:
    for table, required_columns in EXPECTED_COLUMNS.items():
        definition = database.execute(
            "SELECT type FROM sqlite_schema WHERE name = ?", (table,)
        ).fetchone()
        columns = database.execute(
            "SELECT name FROM pragma_table_info(?)", (table,)
        )
        if definition != ("table",) or not required_columns.issubset(
            name for name, in columns
        ):
            raise ValueError(f"Expected teammate SQLite schema for table {table}.")

    trigger = database.execute(
        "SELECT 1 FROM sqlite_schema WHERE type = 'trigger' AND tbl_name = 'sessions'"
    ).fetchone()
    if trigger:
        raise ValueError("The sessions table has a trigger. Review the database before importing.")

    if database.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
        raise ValueError("The SQLite database did not pass quick_check.")


def import_database(source: Path, destination: Path) -> None:
    source = source.resolve(strict=True)
    destination = destination.absolute()
    if any(Path(f"{destination}{suffix}").exists() for suffix in ("", "-wal", "-shm", "-journal")):
        raise FileExistsError(f"Destination already exists: {destination}")

    destination.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(prefix=".teammate-db-", dir=destination.parent, delete=False) as file:
        temporary = Path(file.name)
    try:
        with (
            closing(sqlite3.connect(f"{source.as_uri()}?mode=ro", uri=True)) as original,
            closing(sqlite3.connect(temporary)) as copy,
        ):
            original.backup(copy)
            copy.execute("PRAGMA trusted_schema = OFF")
            copy.execute("PRAGMA journal_mode = DELETE").fetchone()
            validate_database(copy)
            with copy:
                copy.execute("DELETE FROM sessions")

        # Windows rename refuses an existing destination. POSIX rename replaces it.
        if os.name == "nt":
            temporary.rename(destination)
        else:
            os.link(temporary, destination)
    finally:
        temporary.unlink(missing_ok=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="Path to the teammate server/data/app.db")
    parser.add_argument(
        "--destination",
        type=Path,
        default=Path(__file__).resolve().parents[1] / "data" / "teammate.db",
        help="New SQLite database path (default: data/teammate.db under the backend)",
    )
    args = parser.parse_args()
    try:
        import_database(args.source, args.destination)
    except (OSError, ValueError, sqlite3.Error) as error:
        parser.exit(1, f"{error}\n")
    print(f"SQLite working copy created at {args.destination.resolve()}")


if __name__ == "__main__":
    main()
