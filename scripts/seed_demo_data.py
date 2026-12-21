#!/usr/bin/env python3
"""Seed sample rooms, bookings, and transactions into MongoDB.

Reads MONGODB_URI from the environment or from the project .env file.
"""

import argparse
import os
import random
from datetime import UTC, date, datetime, time, timedelta
from pathlib import Path

ROOMS_DATA = [
    {
        "_id": "101",
        "name": "Deluxe King Elegance",
        "type": "Standard",
        "price": 750000.0,
        "status": "Trống",
        "image": "https://images.unsplash.com/photo-1618773928121-c32242e63f39?auto=format&fit=crop&w=700&q=80",
        "beds": "1 Giường King lớn",
        "view": "Hướng hoa viên nội khu",
        "size": "38m²",
        "maxGuests": 2,
        "currentGuest": None,
    },
    {
        "_id": "102",
        "name": "Superior Twin Balcony",
        "type": "Superior",
        "price": 1100000.0,
        "status": "Đang thuê",
        "image": "https://images.unsplash.com/photo-1590490360182-c33d57733427?auto=format&fit=crop&w=700&q=80",
        "beds": "2 Giường Twin êm ái",
        "view": "Ban công hướng biển",
        "size": "45m²",
        "maxGuests": 2,
        "currentGuest": "TRẦN HẢI ĐĂNG",
    },
    {
        "_id": "103",
        "name": "Standard Garden View",
        "type": "Standard",
        "price": 750000.0,
        "status": "Trống",
        "image": "https://images.unsplash.com/photo-1595526114035-0d45ed16cfbf?auto=format&fit=crop&w=700&q=80",
        "beds": "1 Giường đôi",
        "view": "Vườn nhiệt đới",
        "size": "35m²",
        "maxGuests": 2,
        "currentGuest": None,
    },
    {
        "_id": "104",
        "name": "Superior Ocean Front",
        "type": "Superior",
        "price": 1250000.0,
        "status": "Trống",
        "image": "https://images.unsplash.com/photo-1566665797739-1674de7a421a?auto=format&fit=crop&w=700&q=80",
        "beds": "2 Giường Queen",
        "view": "Trực diện biển",
        "size": "48m²",
        "maxGuests": 3,
        "currentGuest": None,
    },
    {
        "_id": "201",
        "name": "Executive Suite Hoàng Gia",
        "type": "Suite",
        "price": 2200000.0,
        "status": "Đã đặt",
        "image": "https://images.unsplash.com/photo-1582719478250-c89cae4dc85b?auto=format&fit=crop&w=700&q=80",
        "beds": "Giường King Hoàng gia",
        "view": "View đại dương toàn cảnh",
        "size": "68m²",
        "maxGuests": 3,
        "currentGuest": "LÊ THỊ HỒNG NHUNG",
    },
    {
        "_id": "202",
        "name": "Premier Family Suite",
        "type": "Suite",
        "price": 2800000.0,
        "status": "Đang thuê",
        "image": "https://images.unsplash.com/photo-1566665797739-1674de7a421a?auto=format&fit=crop&w=700&q=80",
        "beds": "1 King + 2 Single Bed",
        "view": "Tầng cao hướng vịnh",
        "size": "75m²",
        "maxGuests": 4,
        "currentGuest": "LÊ MINH KHANG",
    },
    {
        "_id": "203",
        "name": "Signature Ocean Suite",
        "type": "Suite",
        "price": 2500000.0,
        "status": "Trống",
        "image": "https://images.unsplash.com/photo-1591088398332-8a7791972843?auto=format&fit=crop&w=700&q=80",
        "beds": "1 King Bed Luxury",
        "view": "Bình minh vịnh biển",
        "size": "70m²",
        "maxGuests": 2,
        "currentGuest": None,
    },
    {
        "_id": "204",
        "name": "Club Executive Panorama",
        "type": "Suite",
        "price": 2900000.0,
        "status": "Đang dọn",
        "image": "https://images.unsplash.com/photo-1618773928121-c32242e63f39?auto=format&fit=crop&w=700&q=80",
        "beds": "1 King Bed VIP",
        "view": "Góc nhìn 270 độ biển",
        "size": "80m²",
        "maxGuests": 3,
        "currentGuest": None,
    },
    {
        "_id": "301",
        "name": "Presidential Ocean Villa",
        "type": "Villa",
        "price": 5800000.0,
        "status": "Đang thuê",
        "image": "https://images.unsplash.com/photo-1602002418082-a4443e081dd1?auto=format&fit=crop&w=700&q=80",
        "beds": "Hồ bơi riêng & 2 King Beds",
        "view": "Trực diện bãi biển riêng",
        "size": "140m²",
        "maxGuests": 6,
        "currentGuest": "DAVID NGUYỄN",
    },
    {
        "_id": "302",
        "name": "Royal Penthouse Skyview",
        "type": "Villa",
        "price": 8500000.0,
        "status": "Trống",
        "image": "https://images.unsplash.com/photo-1578683010236-d716f9a3f461?auto=format&fit=crop&w=700&q=80",
        "beds": "Jacuzzi riêng & Phòng rượu VIP",
        "view": "Tầng 25 ngắm 360 độ thành phố",
        "size": "210m²",
        "maxGuests": 4,
        "currentGuest": None,
    },
    {
        "_id": "303",
        "name": "Grand Beachfront Pool Villa",
        "type": "Villa",
        "price": 7200000.0,
        "status": "Đã đặt",
        "image": "https://images.unsplash.com/photo-1540541338287-41700207dee6?auto=format&fit=crop&w=700&q=80",
        "beds": "Private Infinity Pool & 3 King",
        "view": "Bãi cát trắng mịn riêng",
        "size": "250m²",
        "maxGuests": 8,
        "currentGuest": "HOÀNG THÙY DƯƠNG",
    },
    {
        "_id": "304",
        "name": "Imperial Sky Villa",
        "type": "Villa",
        "price": 9500000.0,
        "status": "Trống",
        "image": "https://images.unsplash.com/photo-1582719478250-c89cae4dc85b?auto=format&fit=crop&w=700&q=80",
        "beds": "2 King + Sân trực thăng",
        "view": "Đỉnh khách sạn 360 độ",
        "size": "300m²",
        "maxGuests": 6,
        "currentGuest": None,
    },
]

HO_DEM = [
    "NGUYỄN VĂN", "TRẦN HẢI", "LÊ THỊ", "PHẠM QUỐC", "HOÀNG MINH", "VŨ ĐĂNG",
    "ĐẶNG THỊ", "BÙI TIẾN", "ĐỖ MỸ", "PHAN THANH", "VÕ TRỌNG", "DƯƠNG TIẾN",
    "NGÔ BẢO", "LÝ THÁI", "MAI THỊ", "TRỊNH KIM",
]
TEN = [
    "AN", "BÌNH", "CƯỜNG", "DŨNG", "ĐĂNG", "GIANG", "HẢI", "HÙNG", "KHOA", "KHANG",
    "LONG", "LINH", "NAM", "NGÂN", "PHÚC", "QUÂN", "SƠN", "THẮNG", "THẢO", "TOÀN",
    "TÙNG", "UYÊN", "VINH", "VIỆT",
]
METHODS = ["VietQR", "Tiền mặt", "Thẻ tín dụng"]
ADDONS_LIST = [
    ["Buffet Ăn Sáng Hoàng Gia"],
    ["Đưa Đón Sân Bay Khứ Hồi"],
    ["Buffet Ăn Sáng Hoàng Gia", "Lotus Spa VIP"],
    ["Lotus Spa VIP"],
    [],
]
STAFFS = [
    "Cổng Online VietQR",
    "Phạm Đăng Khoa",
    "Lê Hoàng Nam",
    "Nguyễn Thu Thảo",
    "Hoàng Minh Quân",
]

DEFAULT_CCCD_FRONT = "https://images.unsplash.com/photo-1618005182384-a83a8bd57fbe?auto=format&fit=crop&w=600&q=80"
DEFAULT_CCCD_BACK = "https://images.unsplash.com/photo-1618005182384-a83a8bd57fbe?auto=format&fit=crop&w=600&q=80"


def load_mongodb_uri() -> str:
    uri = os.environ.get("MONGODB_URI")
    if uri and uri.strip():
        return uri.strip()

    env_candidates = [
        Path(__file__).resolve().parent.parent / ".env",
        Path.cwd() / ".env",
    ]
    for env_path in env_candidates:
        if not env_path.is_file():
            continue
        for raw_line in env_path.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            if key.strip() == "MONGODB_URI":
                return value.strip().strip('"').strip("'")

    raise RuntimeError(
        "Missing MONGODB_URI environment variable. Set MONGODB_URI or define it in .env."
    )


def resolve_database(client, db_override: str | None, pymongo_module):
    if db_override:
        return client[db_override]
    try:
        default_db = client.get_default_database()
        if default_db is not None:
            return default_db
    except pymongo_module.errors.ConfigurationError:
        pass
    return client["hotel_management"]


def build_rooms() -> list[dict]:
    now = datetime.now(UTC)
    return [{**room, "createdAt": now, "updatedAt": now} for room in ROOMS_DATA]


def build_bookings(rooms: list[dict], count: int = 55) -> list[dict]:
    statuses = ["Đã hoàn thành", "Đã check-in", "Chờ check-in", "Đã hủy"]
    status_weights = [0.45, 0.25, 0.20, 0.10]
    bookings = []

    for i in range(1, count + 1):
        booking_id = f"BK-{1000 + i}"
        customer_name = f"{random.choice(HO_DEM)} {random.choice(TEN)}"
        phone = f"09{random.randint(10000000, 99999999)}"
        cccd = f"0{random.randint(10, 99)}{random.randint(1975, 2004)}{random.randint(100000, 999999)}"
        dob = f"{random.randint(1980, 2002)}-{random.randint(1, 12):02d}-{random.randint(1, 28):02d}"

        room = random.choice(rooms)
        month = random.randint(8, 11)
        day = random.randint(1, 25)
        nights = random.randint(1, 6)
        check_in_date = date(2026, month, day)
        check_out_date = check_in_date + timedelta(days=nights)
        check_in_str = check_in_date.isoformat()
        check_out_str = check_out_date.isoformat()

        addons = random.choice(ADDONS_LIST)
        addon_cost = len(addons) * 450000.0
        minibar = random.choice([0.0, 120000.0, 250000.0, 450000.0])
        total_amount = (room["price"] * nights) + addon_cost + minibar

        status = random.choices(statuses, weights=status_weights)[0]
        deposit_amount = float(round(total_amount * 0.5))
        deposit_method = random.choice(METHODS)
        payment_plan = "DEPOSIT_50" if deposit_amount > 0 else "PAY_AT_HOTEL"
        guarantee_type = "GUARANTEED" if deposit_amount > 0 else "NON_GUARANTEED"

        if status == "Đã hoàn thành":
            paid_amount = total_amount
            remaining_amount = 0.0
        elif status in ("Đã check-in", "Chờ check-in"):
            paid_amount = deposit_amount
            remaining_amount = total_amount - deposit_amount
        else:
            paid_amount = 0.0
            remaining_amount = 0.0

        created_at_instant = datetime.combine(
            check_in_date,
            time(random.randint(8, 20), random.randint(0, 59)),
            tzinfo=UTC,
        )

        bookings.append(
            {
                "_id": booking_id,
                "customerName": customer_name,
                "phone": phone,
                "cccd": cccd,
                "cccdDate": "2021-08-20",
                "cccdPlace": "Cục CSQLHC về TTXH",
                "dob": dob,
                "cccdFront": DEFAULT_CCCD_FRONT,
                "cccdBack": DEFAULT_CCCD_BACK,
                "roomId": room["_id"],
                "roomName": room["name"],
                "checkIn": check_in_str,
                "checkOut": check_out_str,
                "nights": nights,
                "guestCount": min(2, room["maxGuests"]),
                "addons": addons,
                "minibar": minibar,
                "totalAmount": total_amount,
                "depositAmount": deposit_amount,
                "depositMethod": deposit_method,
                "paymentPlan": payment_plan,
                "guaranteeType": guarantee_type,
                "paidAmount": paid_amount,
                "remainingAmount": remaining_amount,
                "status": status,
                "createdAt": check_in_str,
                "createdAtInstant": created_at_instant,
                "holdExtensionCount": 0,
            }
        )

    return bookings


def build_transactions(booking_count: int = 55, per_month: int = 11) -> list[dict]:
    tx_templates = [
        ("Đặt cọc giữ phòng 50%", [1500000.0, 2200000.0, 2900000.0, 4200000.0]),
        ("Quyết toán trả phòng hoàn tất", [2500000.0, 3600000.0, 5800000.0, 8500000.0, 14000000.0]),
        ("Thanh toán toàn bộ 100%", [4400000.0, 6800000.0, 11500000.0, 19500000.0]),
        ("Tiền phòng & Dịch vụ phát sinh", [500000.0, 950000.0, 1800000.0]),
    ]
    transactions = []
    counter = 1

    for month in range(1, 11):
        for _ in range(per_month):
            tx_dt = datetime(
                2026,
                month,
                random.randint(1, 28),
                random.randint(7, 22),
                random.randint(0, 59),
                tzinfo=UTC,
            )
            tx_id = f"TX-{260000 + counter}"
            counter += 1

            method = random.choice(METHODS)
            tx_type, amount_choices = random.choice(tx_templates)
            category = "SERVICE" if "Dịch vụ" in tx_type else "ROOM"
            staff = "Cổng Online VietQR" if method == "VietQR" else random.choice(STAFFS[1:])

            transactions.append(
                {
                    "_id": tx_id,
                    "bookingId": f"BK-{random.randint(1001, 1000 + booking_count)}",
                    "customerName": f"{random.choice(HO_DEM)} {random.choice(TEN)}",
                    "type": tx_type,
                    "category": category,
                    "method": method,
                    "amount": random.choice(amount_choices),
                    "date": tx_dt.strftime("%d/%m/%Y %H:%M"),
                    "year": 2026,
                    "month": month,
                    "staff": staff,
                    "status": "Đã hoàn tất",
                    "createdAtInstant": tx_dt,
                }
            )

    return transactions


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Seed demo data for Grand Hotel backend.")
    parser.add_argument(
        "--db",
        default=None,
        help="Target MongoDB database name (defaults to URI database or 'hotel_management').",
    )
    return parser.parse_args()


def main() -> None:
    args = parse_args()
    import pymongo

    uri = load_mongodb_uri()
    client = pymongo.MongoClient(uri)
    try:
        db = resolve_database(client, args.db, pymongo)
        random.seed(42)

        rooms = build_rooms()
        db.rooms.delete_many({})
        db.rooms.insert_many(rooms)
        print(f"Seeded {len(rooms)} rooms into '{db.name}.rooms'.")

        bookings = build_bookings(rooms)
        db.bookings.delete_many({})
        db.bookings.insert_many(bookings)
        print(f"Seeded {len(bookings)} bookings into '{db.name}.bookings'.")

        transactions = build_transactions(booking_count=len(bookings))
        db.transactions.delete_many({})
        db.transactions.insert_many(transactions)
        print(f"Seeded {len(transactions)} transactions into '{db.name}.transactions'.")

        print("\nCollection counts:")
        for collection in ("rooms", "bookings", "transactions", "users", "roles"):
            print(f"  {collection}: {db[collection].count_documents({})}")
    finally:
        client.close()


if __name__ == "__main__":
    main()
