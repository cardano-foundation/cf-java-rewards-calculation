package org.cardanofoundation.rewards.calculation;

import org.cardanofoundation.rewards.calculation.config.NetworkConfig;
import org.cardanofoundation.rewards.calculation.domain.Delegator;
import org.cardanofoundation.rewards.calculation.domain.Epoch;
import org.cardanofoundation.rewards.calculation.domain.EpochCalculationResult;
import org.cardanofoundation.rewards.calculation.domain.PoolRewardCalculationResult;
import org.cardanofoundation.rewards.calculation.domain.PoolState;
import org.cardanofoundation.rewards.calculation.domain.ProtocolParameters;
import org.cardanofoundation.rewards.calculation.util.Ratio;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DijkstraPoolRewardsTest {
    private static final Ratio INFLUENCE = Ratio.of(valueOf(3), BigInteger.TEN);
    private static final Ratio CAP = Ratio.of(valueOf(3), BigInteger.TWO);
    private static final Ratio THIRD = Ratio.of(ONE, valueOf(3));
    private static final BigInteger POT = valueOf(130_000);

    private static PoolState pool() {
        return PoolState.builder().poolId("pool").epoch(500).blockCount(2).pledge(valueOf(50))
                .activeStake(valueOf(400)).ownerActiveStake(valueOf(100))
                .fixedCost(valueOf(98)).margin(BigDecimal.ZERO)
                .owners(new HashSet<>(Set.of("owner"))).rewardAddress("owner")
                .delegators(new HashSet<>(Set.of(new Delegator("owner", valueOf(100)),
                        new Delegator("member", valueOf(300))))).build();
    }

    private static DijkstraPoolRewards rules(int major, Ratio cap) {
        return new DijkstraPoolRewards(major, 2, INFLUENCE, cap, valueOf(198), THIRD,
                pool -> Ratio.from(pool.getMargin()));
    }

    private static PoolRewardCalculationResult calculate(DijkstraPoolRewards rules, PoolState pool) {
        return rules.calculatePoolRewardInEpoch(pool, 5, valueOf(1000), valueOf(500), POT,
                Set.of("owner"), Set.of(), Set.of());
    }

    @Test
    void capUsesDeclaredPledgeAndLeavesPerformanceAndSharesUncapped() {
        PoolState pool = pool();
        var result = calculate(rules(12, CAP), pool);
        // sigma' = 3/40, p' = 1/20, maxPool' = floor(7597.5), performance = 1/2.
        assertEquals(valueOf(7597), result.getOptimalPoolReward());
        assertEquals(new BigDecimal("0.5"), result.getApparentPoolPerformance());
        assertEquals(valueOf(3798), result.getPoolReward());
        assertEquals(valueOf(1998), result.getOperatorReward());
        assertEquals(1, result.getMemberRewards().size());
        assertEquals(valueOf(1800), result.getMemberRewards().iterator().next().getAmount());
        assertEquals(valueOf(198), result.getPoolCost());
        assertEquals(valueOf(98), pool.getFixedCost());
        assertEquals(BigDecimal.ZERO, pool.getMargin());
    }

    @Test
    void translatedPreviousParametersCanCapBeforeCostAndMarginFloorsActivate() {
        var result = calculate(rules(11, CAP), pool());
        assertEquals(valueOf(3798), result.getPoolReward());
        assertEquals(valueOf(98), result.getPoolCost());
        assertEquals(BigDecimal.ZERO, result.getPoolMargin());
        assertEquals(valueOf(1023), result.getOperatorReward());
        assertEquals(valueOf(2775), result.getMemberRewards().iterator().next().getAmount());
        assertEquals(valueOf(1998), calculate(rules(13, CAP), pool()).getOperatorReward());
    }

    @Test
    void higherCertificateTermsWinAndExactThirdSurvivesRounding() {
        var rules = new DijkstraPoolRewards(12, 2, INFLUENCE, CAP, ONE, Ratio.ZERO, p -> THIRD);
        PoolState pool = pool();
        pool.setFixedCost(valueOf(198));
        pool.setMargin(new BigDecimal("0.3333333333333333"));
        assertEquals(valueOf(1998), calculate(rules, pool).getOperatorReward());
        pool.setFixedCost(valueOf(4000));
        assertEquals(valueOf(3798), calculate(rules, pool).getOperatorReward());
    }

    @Test
    void removedAndNonBindingLeveragePreserveSaturation() {
        for (var rules : List.of(rules(12, null), rules(12, Ratio.of(valueOf(100))))) {
            assertEquals(valueOf(41170), calculate(rules, pool()).getOptimalPoolReward());
            BigInteger supply = valueOf(45_000_000_000_000_000L);
            assertEquals(supply.divide(BigInteger.TWO), rules.maximum(supply, supply, supply, supply));
        }
        PoolState pool = pool();
        pool.setPledge(ZERO);
        assertEquals(ZERO, calculate(rules(12, CAP), pool).getPoolReward());
        assertEquals(valueOf(20000), calculate(rules(12, null), pool).getPoolReward());
    }

    @Test
    void unmetPledgeNoBlocksAndZeroStakeEarnNothing() {
        PoolState pool = pool();
        pool.setPledge(valueOf(101));
        assertEquals(ZERO, calculate(rules(12, CAP), pool).getPoolReward());
        pool.setPledge(ZERO);
        pool.setBlockCount(0);
        assertEquals(ZERO, calculate(rules(12, null), pool).getPoolReward());
        pool.setBlockCount(2);
        pool.setActiveStake(ZERO);
        pool.setOwnerActiveStake(ZERO);
        pool.setDelegators(new HashSet<>());
        assertEquals(ZERO, calculate(rules(12, null), pool).getDistributedPoolReward());
    }

    @Test
    void memberDustIsNotReassignedToOperatorOrOtherMembers() {
        PoolState pool = pool();
        pool.setDelegators(new HashSet<>(Set.of(new Delegator("a", ONE),
                new Delegator("b", valueOf(299)))));
        pool.setFixedCost(valueOf(199));
        var result = calculate(rules(12, CAP), pool);
        assertEquals(valueOf(3798), result.getPoolReward());
        assertEquals(valueOf(1998), result.getOperatorReward());
        assertEquals(List.of(valueOf(5), valueOf(1793)), result.getMemberRewards().stream()
                .map(member -> member.getAmount()).sorted().toList());
        assertEquals(valueOf(3796), result.getDistributedPoolReward());
    }

    @Test
    void neverRegisteredOperatorDoesNotPreventMemberRewards() {
        var result = rules(12, CAP).calculatePoolRewardInEpoch(pool(), 5, valueOf(1000),
                valueOf(500), POT, Set.of(), Set.of(), Set.of());
        assertEquals(ZERO, result.getOperatorReward());
        assertEquals(valueOf(1998), result.getUnspendableEarnedRewards());
        assertEquals(valueOf(1800), result.getDistributedPoolReward());
    }

    @Test
    void rejectsInvalidRatiosAndPoolCount() {
        assertThrows(IllegalArgumentException.class, () -> rules(12, THIRD));
        assertThrows(IllegalArgumentException.class, () -> new DijkstraPoolRewards(
                12, 0, INFLUENCE, CAP, ZERO, THIRD, p -> Ratio.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new DijkstraPoolRewards(
                12, 2, INFLUENCE, CAP, ZERO, CAP, p -> Ratio.ZERO));
        PoolState pool = pool();
        pool.setMargin(BigDecimal.TEN);
        assertThrows(IllegalArgumentException.class, () -> calculate(rules(12, CAP), pool));
    }

    @Test
    void wholeEpochMovesUnspendableRewardsToTreasuryAndRemainderToReserves() {
        var paid = epoch(rules(12, CAP), Set.of(), Set.of());
        assertEquals(POT, paid.getTotalPoolRewardsPot());
        assertEquals(1, paid.getPoolRewardCalculationResults().size());
        assertEquals(valueOf(3798), paid.getTotalDistributedRewards());
        assertEquals(valueOf(32600), paid.getTreasury());
        assertEquals(valueOf(2_026_202), paid.getReserves());

        var unclaimed = epoch(rules(12, CAP), Set.of("member"), Set.of("owner"));
        assertEquals(ZERO, unclaimed.getTotalDistributedRewards());
        assertEquals(valueOf(3798), unclaimed.getTreasuryCalculationResult().getUnspendableEarnedRewards());
        assertEquals(valueOf(36398), unclaimed.getTreasury());
        assertEquals(paid.getReserves(), unclaimed.getReserves());
    }

    @Test
    void originalEpochApiKeepsLegacyResultsEvenAfterDijkstraCall() {
        epoch(rules(12, CAP), Set.of(), Set.of());
        var result = epoch(null, Set.of(), Set.of());
        var pool = result.getPoolRewardCalculationResults().get(0);
        assertEquals(valueOf(41170), pool.getOptimalPoolReward());
        assertEquals(valueOf(20585), pool.getPoolReward());
        assertEquals(valueOf(5219), pool.getOperatorReward());
        assertEquals(valueOf(20584), result.getTotalDistributedRewards());
        assertEquals(valueOf(2_009_416), result.getReserves());
    }

    private static EpochCalculationResult epoch(DijkstraPoolRewards rules, Set<String> early, Set<String> late) {
        var network = NetworkConfig.getMainnetConfig();
        network.setTotalLovelace(valueOf(2_001_000));
        network.setExpectedSlotsPerEpoch(100);
        var params = new ProtocolParameters(BigDecimal.ZERO, new BigDecimal("0.2"),
                new BigDecimal("0.05"), 2, new BigDecimal("0.3"));
        var info = new Epoch(500, valueOf(62500), 5, valueOf(500), 5);
        var registered = new HashSet<>(Set.of("owner", "member"));
        if (rules == null) {
            return EpochCalculation.calculateEpochRewardPots(502, valueOf(2_000_000), valueOf(100), params,
                    info, Set.of(), new HashSet<>(early), List.of(), List.of("pool"), List.of(pool()),
                    new HashSet<>(late), registered, registered, new HashSet<>(), new HashSet<>(), network);
        }
        return EpochCalculation.calculateEpochRewardPots(502, valueOf(2_000_000), valueOf(100), params,
                info, Set.of(), new HashSet<>(early), List.of(), List.of("pool", "outside-go"), List.of(pool()),
                new HashSet<>(late), registered, registered, new HashSet<>(), new HashSet<>(), network, rules);
    }
}
