#!/usr/bin/env python3
"""
Script dọn dữ liệu kiểm thử QA (BUG-08) cho MongoDB Hotel Management.

Mặc định chạy ở chế độ --dry-run (chỉ liệt kê bản ghi dự kiến xóa/sửa, không thay đổi DB).
Truyền --apply để thực thi xóa/cập nhật.
"""

import argparse
import os
import re
import sys
import datetime

PROTECTED_SYSTEM_ROLES = {
    "ROLE_SYSADMIN",
    "ROLE_ADMIN",
    "ROLE_MANAGER",
    "ROLE_RECEPTIONIST",
    "ROLE_CASHIER",
    "ROLE_HOUSEKEEPING",
    "ROLE_USER",
}

TEST_ROOM_IDS = ["10001", "999"]
TEST_ROLE_IDS = ["ROLE_TEST_QA_AUDITOR", "TEST_QA_AUDITOR"]
TEST_TX_IDS = ["TX-6E177BBE"]
ROOM_104_DEFAULT_NAME = "Superior Ocean Front"

TEST_TAG_REGEX = re.compile(r"\[TEST\]", re.IGNORECASE)
QA_USERNAME_REGEX = re.compile(r"^qa_", re.IGNORECASE)
SUPERMAN_REGEX = re.compile(r"\s*[-–—|/:]*\s*siêu nhân\s*[-–—|/:]*\s*", re.IGNORECASE)


def load_mongodb_uri():
    uri = os.environ.get("MONGODB_URI")
    if uri:
        return uri.strip()
    env_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env")
    if os.path.exists(env_path):
        with open(env_path, "r", encoding="utf-8") as env_file:
            for line in env_file:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, value = line.split("=", 1)
                if key.strip() == "MONGODB_URI":
                    return value.strip().strip('"').strip("'")
    raise RuntimeError(
        "Missing MONGODB_URI environment variable. Set MONGODB_URI or define it in be_project/.env."
    )


def resolve_database(client, db_override, pymongo_module):
    if db_override:
        return client[db_override]
    try:
        default_db = client.get_default_database()
        if default_db is not None:
            return default_db
    except pymongo_module.errors.ConfigurationError:
        pass
    return client["hotel_management"]


def clean_room_104_name(raw_name):
    cleaned = SUPERMAN_REGEX.sub(" ", raw_name or "")
    cleaned = re.sub(r"\s{2,}", " ", cleaned).strip(" -–—|/:")
    return cleaned if cleaned else ROOM_104_DEFAULT_NAME


def is_sysadmin_user(doc):
    username = str(doc.get("username") or "").strip().lower()
    role_id = str(doc.get("roleId") or "").strip().upper()
    roles = [str(r).strip().upper() for r in (doc.get("roles") or [])]
    return username == "sysadmin" or role_id == "ROLE_SYSADMIN" or "ROLE_SYSADMIN" in roles


def find_targets(db):
    targets = {
        "rooms_to_delete": [],
        "room_104_update": None,
        "roles_to_delete": [],
        "transactions_to_delete": [],
        "users_to_delete": [],
        "bookings_to_delete": [],
        "room_night_locks_to_delete": [],
        "booking_sagas_to_delete": [],
    }

    # 1. Rooms
    room_query = {
        "$or": [
            {"_id": {"$in": TEST_ROOM_IDS}},
            {"name": TEST_TAG_REGEX},
        ]
    }
    targets["rooms_to_delete"] = list(db.rooms.find(room_query, {"_id": 1, "name": 1, "type": 1}))

    room_104 = db.rooms.find_one({"_id": "104"})
    if room_104:
        old_name = str(room_104.get("name") or "")
        if re.search(r"siêu nhân", old_name, re.IGNORECASE):
            new_name = clean_room_104_name(old_name)
            targets["room_104_update"] = {
                "_id": "104",
                "old_name": old_name,
                "new_name": new_name,
            }

    # 2. Roles (strictly exclude protected system roles)
    role_query = {
        "$or": [
            {"_id": {"$in": TEST_ROLE_IDS}},
            {"_id": TEST_TAG_REGEX},
            {"name": TEST_TAG_REGEX},
        ]
    }
    for doc in db.roles.find(role_query, {"_id": 1, "name": 1}):
        role_id = str(doc.get("_id") or "").strip().upper()
        if role_id in PROTECTED_SYSTEM_ROLES:
            continue
        targets["roles_to_delete"].append(doc)

    # 3. Transactions
    tx_query = {
        "$or": [
            {"_id": {"$in": TEST_TX_IDS}},
            {"_id": TEST_TAG_REGEX},
            {"bookingId": TEST_TAG_REGEX},
            {"customerName": TEST_TAG_REGEX},
            {"type": TEST_TAG_REGEX},
            {"staff": TEST_TAG_REGEX},
        ]
    }
    targets["transactions_to_delete"] = list(
        db.transactions.find(tx_query, {"_id": 1, "bookingId": 1, "customerName": 1, "amount": 1, "status": 1})
    )

    # 4. Users (strictly exclude sysadmin)
    user_query = {
        "$or": [
            {"username": QA_USERNAME_REGEX},
            {"email": QA_USERNAME_REGEX},
            {"username": {"$regex": r"^a@b$", "$options": "i"}},
            {"email": {"$regex": r"^a@b$", "$options": "i"}},
            {"username": TEST_TAG_REGEX},
            {"fullName": TEST_TAG_REGEX},
            {"name": TEST_TAG_REGEX},
            {"email": TEST_TAG_REGEX},
        ]
    }
    for doc in db.users.find(user_query, {"_id": 1, "username": 1, "email": 1, "roleId": 1, "roles": 1, "fullName": 1}):
        if is_sysadmin_user(doc):
            continue
        targets["users_to_delete"].append(doc)

    # 5. Bookings
    booking_query = {
        "$or": [
            {"roomId": {"$in": TEST_ROOM_IDS}},
            {"customerName": TEST_TAG_REGEX},
            {"username": TEST_TAG_REGEX},
            {"username": QA_USERNAME_REGEX},
            {"username": {"$regex": r"^a@b$", "$options": "i"}},
        ]
    }
    targets["bookings_to_delete"] = list(
        db.bookings.find(booking_query, {"_id": 1, "roomId": 1, "customerName": 1, "username": 1, "status": 1})
    )
    matched_booking_ids = [b["_id"] for b in targets["bookings_to_delete"]]

    # 6. Related room_night_locks & booking_sagas
    orphan_or = [{"roomId": {"$in": TEST_ROOM_IDS}}]
    if matched_booking_ids:
        orphan_or.append({"bookingId": {"$in": matched_booking_ids}})
    orphan_query = {"$or": orphan_or}

    if "room_night_locks" in db.list_collection_names():
        targets["room_night_locks_to_delete"] = list(
            db.room_night_locks.find(orphan_query, {"_id": 1, "bookingId": 1, "roomId": 1, "night": 1})
        )
    if "booking_sagas" in db.list_collection_names():
        targets["booking_sagas_to_delete"] = list(
            db.booking_sagas.find(orphan_query, {"_id": 1, "bookingId": 1, "roomId": 1, "status": 1})
        )

    return targets


def print_targets(targets):
    print("\n=== DANH SÁCH DỮ LIỆU KIỂM THỬ QA PHÁT HIỆN ===")

    print(f"\n[rooms] Xóa: {len(targets['rooms_to_delete'])}")
    for doc in targets["rooms_to_delete"]:
        print(f"  - _id={doc.get('_id')} | name={doc.get('name')} | type={doc.get('type')}")

    print(f"\n[rooms] Sửa tên phòng 104: {1 if targets['room_104_update'] else 0}")
    if targets["room_104_update"]:
        upd = targets["room_104_update"]
        print(f"  - _id=104 | '{upd['old_name']}' -> '{upd['new_name']}'")

    print(f"\n[roles] Xóa: {len(targets['roles_to_delete'])}")
    for doc in targets["roles_to_delete"]:
        print(f"  - _id={doc.get('_id')} | name={doc.get('name')}")

    print(f"\n[transactions] Xóa: {len(targets['transactions_to_delete'])}")
    for doc in targets["transactions_to_delete"]:
        print(
            f"  - _id={doc.get('_id')} | bookingId={doc.get('bookingId')} "
            f"| customer={doc.get('customerName')} | amount={doc.get('amount')} | status={doc.get('status')}"
        )

    print(f"\n[users] Xóa: {len(targets['users_to_delete'])}")
    for doc in targets["users_to_delete"]:
        print(
            f"  - _id={doc.get('_id')} | username={doc.get('username')} "
            f"| email={doc.get('email')} | roleId={doc.get('roleId')}"
        )

    print(f"\n[bookings] Xóa: {len(targets['bookings_to_delete'])}")
    for doc in targets["bookings_to_delete"]:
        print(
            f"  - _id={doc.get('_id')} | roomId={doc.get('roomId')} "
            f"| customer={doc.get('customerName')} | username={doc.get('username')} | status={doc.get('status')}"
        )

    print(f"\n[room_night_locks] Xóa: {len(targets['room_night_locks_to_delete'])}")
    for doc in targets["room_night_locks_to_delete"]:
        print(f"  - _id={doc.get('_id')} | bookingId={doc.get('bookingId')} | roomId={doc.get('roomId')}")

    print(f"\n[booking_sagas] Xóa: {len(targets['booking_sagas_to_delete'])}")
    for doc in targets["booking_sagas_to_delete"]:
        print(f"  - _id={doc.get('_id')} | bookingId={doc.get('bookingId')} | roomId={doc.get('roomId')}")


def apply_cleanup(db, targets):
    print("\n=== THỰC THI DỌN DỮ LIỆU (--apply) ===")
    summary = {}

    room_ids = [d["_id"] for d in targets["rooms_to_delete"]]
    if room_ids:
        res = db.rooms.delete_many({"_id": {"$in": room_ids}})
        summary["rooms_deleted"] = res.deleted_count
    else:
        summary["rooms_deleted"] = 0

    if targets["room_104_update"]:
        upd = targets["room_104_update"]
        res = db.rooms.update_one(
            {"_id": "104"},
            {"$set": {"name": upd["new_name"], "updatedAt": datetime.datetime.now(datetime.timezone.utc)}},
        )
        summary["room_104_updated"] = res.modified_count
    else:
        summary["room_104_updated"] = 0

    role_ids = [d["_id"] for d in targets["roles_to_delete"]]
    if role_ids:
        res = db.roles.delete_many({"_id": {"$in": role_ids}})
        summary["roles_deleted"] = res.deleted_count
    else:
        summary["roles_deleted"] = 0

    tx_ids = [d["_id"] for d in targets["transactions_to_delete"]]
    if tx_ids:
        res = db.transactions.delete_many({"_id": {"$in": tx_ids}})
        summary["transactions_deleted"] = res.deleted_count
    else:
        summary["transactions_deleted"] = 0

    user_ids = [d["_id"] for d in targets["users_to_delete"]]
    if user_ids:
        res = db.users.delete_many({"_id": {"$in": user_ids}})
        summary["users_deleted"] = res.deleted_count
    else:
        summary["users_deleted"] = 0

    booking_ids = [d["_id"] for d in targets["bookings_to_delete"]]
    if booking_ids:
        res = db.bookings.delete_many({"_id": {"$in": booking_ids}})
        summary["bookings_deleted"] = res.deleted_count
    else:
        summary["bookings_deleted"] = 0

    lock_ids = [d["_id"] for d in targets["room_night_locks_to_delete"]]
    if lock_ids:
        res = db.room_night_locks.delete_many({"_id": {"$in": lock_ids}})
        summary["room_night_locks_deleted"] = res.deleted_count
    else:
        summary["room_night_locks_deleted"] = 0

    saga_ids = [d["_id"] for d in targets["booking_sagas_to_delete"]]
    if saga_ids:
        res = db.booking_sagas.delete_many({"_id": {"$in": saga_ids}})
        summary["booking_sagas_deleted"] = res.deleted_count
    else:
        summary["booking_sagas_deleted"] = 0

    print("\n=== TỔNG KẾT ĐÃ THỰC THI ===")
    for key, val in summary.items():
        print(f"  {key}: {val}")


def parse_args():
    parser = argparse.ArgumentParser(
        description="Liệt kê và dọn dữ liệu rác kiểm thử QA (BUG-08) trong MongoDB."
    )
    mode_group = parser.add_mutually_exclusive_group()
    mode_group.add_argument(
        "--dry-run",
        action="store_true",
        help="Chỉ liệt kê bản ghi sẽ bị xóa/cập nhật (mặc định).",
    )
    mode_group.add_argument(
        "--apply",
        action="store_true",
        help="Thực thi xóa/cập nhật trực tiếp trên MongoDB.",
    )
    parser.add_argument(
        "--db",
        default=None,
        help="Tên database MongoDB (mặc định lấy từ URI hoặc 'hotel_management').",
    )
    return parser.parse_args()


def main():
    args = parse_args()
    is_apply = bool(args.apply)

    import pymongo

    uri = load_mongodb_uri()
    client = pymongo.MongoClient(uri)
    try:
        db = resolve_database(client, args.db, pymongo)
        print(f"Database: {db.name} | Mode: {'APPLY' if is_apply else 'DRY-RUN'}")
        targets = find_targets(db)
        print_targets(targets)

        if is_apply:
            apply_cleanup(db, targets)
        else:
            print("\n(Chế độ DRY-RUN: Chưa có thay đổi nào được ghi vào DB. Dùng --apply để thực thi.)")
    finally:
        client.close()


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"Lỗi: {exc}", file=sys.stderr)
        sys.exit(1)
