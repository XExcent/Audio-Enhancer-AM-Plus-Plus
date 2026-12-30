#pragma once

#include <algorithm>

namespace neri::usb {

constexpr int kIsoPacketErrorFailureScore = 8;
constexpr int kMaxPartialTransferIsoErrorPenalty = 2;
constexpr int kMaxCompleteTransferIsoErrorPenalty = 3;

constexpr int isoPacketErrorPenalty(
    int failedPacketCount,
    int totalPacketCount,
    int intervalsPerSecond
) {
    if (failedPacketCount <= 0) {
        return 0;
    }
    const int packetsPerMs = intervalsPerSecond > 0
        ? std::max(1, (intervalsPerSecond - 1) / 1000 + 1)
        : 1;
    const int failedMs = (failedPacketCount - 1) / packetsPerMs + 1;
    const bool completeTransferFailed =
        totalPacketCount > 0 && failedPacketCount >= totalPacketCount;
    if (completeTransferFailed) {
        return std::min(
            kMaxCompleteTransferIsoErrorPenalty,
            std::max(2, failedMs)
        );
    }
    return std::min(kMaxPartialTransferIsoErrorPenalty, std::max(1, failedMs));
}

constexpr int updateIsoPacketErrorScore(
    int currentScore,
    int failedPacketCount,
    int totalPacketCount,
    int intervalsPerSecond
) {
    const int clampedScore = std::clamp(
        currentScore,
        0,
        kIsoPacketErrorFailureScore
    );
    if (failedPacketCount <= 0) {
        return std::max(0, clampedScore - 1);
    }
    return std::min(
        kIsoPacketErrorFailureScore,
        clampedScore + isoPacketErrorPenalty(
            failedPacketCount,
            totalPacketCount,
            intervalsPerSecond
        )
    );
}

constexpr int updateIsoPacketErrorScore(
    int currentScore,
    int failedPacketCount
) {
    if (failedPacketCount <= 0) {
        return std::max(0, currentScore - 1);
    }
    return std::min(
        kIsoPacketErrorFailureScore,
        currentScore + failedPacketCount
    );
}

constexpr bool shouldFailForIsoPacketErrors(int errorScore) {
    return errorScore >= kIsoPacketErrorFailureScore;
}

inline unsigned int completedIsoPacketBytes(
    bool packetCompleted,
    unsigned int requestedLength,
    unsigned int actualLength
) {
    if (!packetCompleted || requestedLength == 0 || actualLength == 0) {
        return 0;
    }
    return std::min(requestedLength, actualLength);
}

} // namespace neri::usb
