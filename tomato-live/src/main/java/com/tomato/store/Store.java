package com.tomato.store;

import com.tomato.domain.*;

import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/** In-memory system of record (single node). All maps are concurrent; invariants are enforced by entity locks. */
public final class Store {
    public final ConcurrentHashMap<String, Account> accounts = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, String> emailIndex = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, Rider> riders = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, Order> orders = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, Offer> offers = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, Deque<String>> ordersByCustomer = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, Deque<String>> ordersByRestaurant = new ConcurrentHashMap<>();

    public void indexOrder(Order o) {
        ordersByCustomer.computeIfAbsent(o.customerId, k -> new ConcurrentLinkedDeque<>()).addFirst(o.id);
        ordersByRestaurant.computeIfAbsent(o.restaurantId, k -> new ConcurrentLinkedDeque<>()).addFirst(o.id);
    }
}
