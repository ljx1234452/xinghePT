package com.commerceai.order;

interface CustomerEmailOtpSender {
    void send(String recipient, String code);
}
