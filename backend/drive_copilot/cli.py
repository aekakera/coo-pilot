"""Import large organizer datasets directly from disk."""

import argparse
from pathlib import Path

from .data import DatasetError, Store
from .main import store_path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    load = commands.add_parser("import", help="Импорт ZIP или каталога с CSV")
    load.add_argument("source", type=Path)
    load.add_argument("--name")
    commands.add_parser("list", help="Показать импортированные смены")
    args = parser.parse_args()
    store = Store(store_path())
    try:
        if args.action == "import":
            if not args.source.exists():
                parser.error(f"Путь не существует: {args.source}")
            dataset = store.import_data(args.source, args.name or args.source.stem)
            print(f"{dataset} | смен: {len(store.list_shifts(dataset))}")
        else:
            for shift in store.list_shifts():
                print(f"{shift['dataset']} | {shift['shift_id']} | {shift['shift_start']} | {shift['dataset_name']}")
    except DatasetError as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
