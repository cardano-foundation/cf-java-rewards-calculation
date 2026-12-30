package org.cardanofoundation.rewards.calculation;

import org.cardanofoundation.rewards.calculation.config.NetworkConfig;
import org.cardanofoundation.rewards.calculation.domain.Delegator;
import org.cardanofoundation.rewards.calculation.domain.PoolRewardCalculationResult;
import org.cardanofoundation.rewards.calculation.domain.PoolState;
import org.cardanofoundation.rewards.calculation.domain.ProtocolParameters;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;

import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PoolRewardsCalculationTest {
    // Stake, pot and block counts from a cardano-node 12.0.1 Conway-to-Dijkstra devnet.
    // Use a post-Vasil epoch to apply the same registration rules on the Preview profile.
    private static PoolRewardCalculationResult reward(int blocks, BigDecimal decentralisation, Set<String> registered) {
        var stake = valueOf(300_000_000_000L);
        var pool = PoolState.builder().poolId("pool").epoch(500).blockCount(blocks).pledge(ZERO)
                .activeStake(stake).ownerActiveStake(ZERO).fixedCost(valueOf(340_000_000)).margin(BigDecimal.ZERO)
                .owners(new HashSet<>()).rewardAddress("operator")
                .delegators(new HashSet<>(Set.of(new Delegator("member", stake)))).build();
        var parameters = ProtocolParameters.builder().decentralisation(decentralisation)
                .optimalPoolCount(100).poolOwnerInfluence(BigDecimal.ZERO).build();
        return PoolRewardsCalculation.calculatePoolRewardInEpoch("pool", pool, 168, parameters,
                valueOf(9_010_805_000_000_000L), valueOf(600_000_000_000L), valueOf(80_615_797_600_000L),
                ZERO, Set.of(), new HashSet<>(), false, new HashSet<>(), registered,
                NetworkConfig.getPreviewConfig());
    }

    @Test
    void repeatingPerformanceRatiosGiveExactWholeLovelaceRewards() {
        var first = reward(56, BigDecimal.ZERO, Set.of("operator", "member"));
        var second = reward(112, BigDecimal.ZERO, Set.of("member"));
        assertEquals(valueOf(2_683_970_997L), first.getOptimalPoolReward());
        assertEquals(valueOf(1_789_313_998L), first.getPoolReward());
        assertEquals(valueOf(3_578_627_996L), second.getPoolReward());
        assertEquals(first.getPoolReward(), first.getDistributedPoolReward());
        // The second operator was unregistered. Its fixed cost stays in reserves.
        assertEquals(valueOf(340_000_000), second.getUnspendableEarnedRewards());
        assertEquals(valueOf(5_027_941_994L), first.getDistributedPoolReward().add(second.getDistributedPoolReward()));
    }

    @Test
    void fractionalLovelaceAreFloored() {
        assertEquals(valueOf(1_341_985_498L), reward(42, BigDecimal.ZERO, Set.of("operator")).getPoolReward());
    }

    @Test
    void zeroStakeHasZeroPerformance() {
        assertEquals(BigDecimal.ZERO, PoolRewardsCalculation.calculateApparentPoolPerformance(
                ZERO, valueOf(100), 1, 3, BigDecimal.ZERO));
        assertEquals(BigDecimal.ZERO, PoolRewardsCalculation.calculateApparentPoolPerformance(
                valueOf(100), ZERO, 1, 3, BigDecimal.ZERO));
    }

    @Test
    void decentralisationThresholdStillOverridesPerformance() {
        assertEquals(valueOf(2_683_970_997L), reward(56, new BigDecimal("0.8"), Set.of("operator")).getPoolReward());
        assertEquals(ZERO, reward(0, BigDecimal.ZERO, Set.of()).getPoolReward());
    }
}
