package com.ticketing.dlq;

public enum DlqStatus {
    QUARANTINED, REDRIVING, REDRIVEN, DISCARDED
}