package dev.agentpay.shop;

/** Something a shop sells. The link is where the offer was found, or empty. */
public record Product(String sku, String title, String description, long amount, String link) {}
