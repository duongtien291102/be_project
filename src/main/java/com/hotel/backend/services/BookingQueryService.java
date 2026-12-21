package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class BookingQueryService {

    private final BookingRepository bookingRepository;
    private final UserRepository userRepository;

    public List<Booking> getBookings(Integer page, Integer size, UserPrincipal currentUser) {
        int safePage = page != null ? Math.max(0, page) : 0;
        int safeSize = size != null ? Math.min(Math.max(1, size), 200) : 500;
        var pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAtInstant"));

        if (HotelDomainUtils.isStaffBookingHandler(currentUser)) {
            List<Booking> list = sortBookingsNewestFirst(
                    bookingRepository.findAllByOrderByCreatedAtInstantDesc(pageable).getContent());
            enrichBookingsWithProfileCccd(list);
            return list;
        }

        List<Booking> ownBookings = bookingRepository.findByUserIdOrderByCreatedAtInstantDesc(currentUser.getId(), pageable)
                .getContent();
        return sortBookingsNewestFirst(ownBookings);
    }

    public List<Booking> sortBookingsNewestFirst(List<Booking> list) {
        Comparator<Booking> cmp = Comparator
                .comparing(Booking::getCreatedAtInstant, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Booking::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Booking::getId, Comparator.nullsLast(Comparator.reverseOrder()));
        return list.stream().sorted(cmp).toList();
    }

    public void enrichBookingsWithProfileCccd(List<Booking> bookings) {
        if (bookings == null || bookings.isEmpty()) {
            return;
        }
        Set<String> userIds = new HashSet<>();
        for (Booking b : bookings) {
            if (b != null
                    && (HotelDomainUtils.isBlank(b.getCccdFront()) || HotelDomainUtils.isBlank(b.getCccdBack()))
                    && !HotelDomainUtils.isBlank(b.getUserId())) {
                userIds.add(b.getUserId().trim());
            }
        }
        Map<String, User> usersById = new HashMap<>();
        if (!userIds.isEmpty()) {
            for (User u : userRepository.findAllById(userIds)) {
                if (u != null && !HotelDomainUtils.isBlank(u.getId())) {
                    usersById.put(u.getId().trim(), u);
                }
            }
        }
        Map<String, User> usersByUsername = new HashMap<>();
        Map<String, User> usersByCccd = new HashMap<>();
        Set<String> missingUsernames = new HashSet<>();
        Set<String> missingCccds = new HashSet<>();

        for (Booking b : bookings) {
            if (b == null || (!HotelDomainUtils.isBlank(b.getCccdFront()) && !HotelDomainUtils.isBlank(b.getCccdBack()))) {
                continue;
            }
            User matched = !HotelDomainUtils.isBlank(b.getUserId()) ? usersById.get(b.getUserId().trim()) : null;
            if (matched == null && !HotelDomainUtils.isBlank(b.getUsername())) {
                String uname = b.getUsername().trim();
                if (!usersByUsername.containsKey(uname) && !missingUsernames.contains(uname)) {
                    User found = userRepository.findByUsername(uname).orElse(null);
                    if (found != null) {
                        usersByUsername.put(uname, found);
                    } else {
                        missingUsernames.add(uname);
                    }
                }
                matched = usersByUsername.get(uname);
            }
            if (matched == null && !HotelDomainUtils.isBlank(b.getCccd())) {
                String cccd = b.getCccd().trim();
                if (!usersByCccd.containsKey(cccd) && !missingCccds.contains(cccd)) {
                    List<User> foundList = userRepository.findAllByCccd(cccd);
                    if (foundList != null && foundList.size() == 1) {
                        usersByCccd.put(cccd, foundList.get(0));
                    } else {
                        missingCccds.add(cccd);
                    }
                }
                matched = usersByCccd.get(cccd);
            }
            if (matched == null) {
                continue;
            }
            boolean usedProfile = false;
            if (HotelDomainUtils.isBlank(b.getCccdFront()) && !HotelDomainUtils.isBlank(matched.getCccdFront())) {
                b.setProfileCccdFront(matched.getCccdFront());
                usedProfile = true;
            }
            if (HotelDomainUtils.isBlank(b.getCccdBack()) && !HotelDomainUtils.isBlank(matched.getCccdBack())) {
                b.setProfileCccdBack(matched.getCccdBack());
                usedProfile = true;
            }
            if (usedProfile) {
                b.setCccdFromProfile(true);
            }
        }
    }
}
