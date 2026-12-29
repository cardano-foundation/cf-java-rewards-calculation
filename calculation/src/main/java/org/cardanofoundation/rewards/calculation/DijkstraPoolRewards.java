package org.cardanofoundation.rewards.calculation;

import org.cardanofoundation.rewards.calculation.domain.Delegator;
import org.cardanofoundation.rewards.calculation.domain.PoolRewardCalculationResult;
import org.cardanofoundation.rewards.calculation.domain.PoolState;
import org.cardanofoundation.rewards.calculation.domain.Reward;
import org.cardanofoundation.rewards.calculation.util.Ratio;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;

import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;
import static java.util.Objects.requireNonNull;
import static org.cardanofoundation.rewards.calculation.util.BigNumberUtils.divide;

/**
 * Pool rules for cardano-node 11.3.0 (cardano-ledger 3fba3781, SnapShots.hs and Shelley/Rewards.hs).
 * Use the previous protocol parameters consumed by the reward update. The first translated
 * set may still have major version 11 and already contain a leverage cap.
 *
 * @param protocolMajor major version of the previous parameters (11 during translation, then 12+)
 * @param optimalPoolCount target number of pools (nOpt)
 * @param poolOwnerInfluence exact pledge influence (a0)
 * @param maxPledgeLeverage optional CIP-50 multiplier, null for no limit
 * @param minPoolCost minimum fixed cost in lovelace
 * @param minPoolMargin minimum operator margin in [0, 1]
 * @param registeredMargin returns the original certificate fraction from the stake snapshot
 */
public record DijkstraPoolRewards(int protocolMajor, int optimalPoolCount, Ratio poolOwnerInfluence,
                                  Ratio maxPledgeLeverage, BigInteger minPoolCost, Ratio minPoolMargin,
                                  Function<PoolState, Ratio> registeredMargin) {
    public DijkstraPoolRewards {
        if (protocolMajor < 11 || optimalPoolCount <= 0 || poolOwnerInfluence.numerator().signum() < 0
                || minPoolCost.signum() < 0) {
            throw new IllegalArgumentException("Invalid Dijkstra reward parameters");
        }
        if (maxPledgeLeverage != null && maxPledgeLeverage.compareTo(Ratio.ONE) < 0) {
            throw new IllegalArgumentException("Maximum pledge leverage must be at least one");
        }
        checkMargin(minPoolMargin);
        requireNonNull(registeredMargin);
    }

    private static void checkMargin(Ratio margin) {
        if (margin.numerator().signum() < 0 || margin.compareTo(Ratio.ONE) > 0) {
            throw new IllegalArgumentException("Pool margin must be between zero and one");
        }
    }

    // maxPool' caps only sigma. Use the declared pledge, even when the owners delegate more.
    BigInteger maximum(BigInteger pot, BigInteger circulation, BigInteger stake, BigInteger pledge) {
        Ratio z0 = Ratio.of(BigInteger.ONE, valueOf(optimalPoolCount));
        Ratio relativePledge = Ratio.of(pledge, circulation);
        Ratio sigma = Ratio.of(stake, circulation).min(z0);
        if (maxPledgeLeverage != null) {
            sigma = sigma.min(maxPledgeLeverage.multiply(relativePledge));
        }
        Ratio p = relativePledge.min(z0);
        Ratio factor4 = z0.subtract(sigma).divide(z0);
        Ratio factor3 = sigma.subtract(p.multiply(factor4)).divide(z0);
        return sigma.add(p.multiply(poolOwnerInfluence).multiply(factor3))
                .divide(Ratio.ONE.add(poolOwnerInfluence)).multiplyAndFloor(pot);
    }

    /**
     * Calculate one producing pool using the same registration sets as EpochCalculation.
     * Registered accounts cover pool reward addresses. Include all member credentials
     * that are unregistered at application time in the deregistration sets.
     * Both early and late deregistrations are applied at the reward boundary, without mutating
     * the supplied sets. All coin amounts are in lovelace.
     */
    public PoolRewardCalculationResult calculatePoolRewardInEpoch(
            PoolState pool, int totalBlocks, BigInteger circulation, BigInteger activeStake, BigInteger pot,
            Set<String> registeredAccounts, Set<String> deregisteredAccounts, Set<String> lateDeregisteredAccounts) {
        BigInteger stake = pool.getActiveStake();
        BigInteger owners = pool.getOwnerActiveStake();
        BigInteger pledge = pool.getPledge();
        BigInteger optimal = pool.getBlockCount() == 0 || owners.compareTo(pledge) < 0 ? ZERO
                : maximum(pot, circulation, stake, pledge);
        Ratio performance = stake.signum() == 0 ? Ratio.ZERO
                : Ratio.of(activeStake.multiply(valueOf(pool.getBlockCount())),
                           stake.multiply(valueOf(Math.max(1, totalBlocks))));
        BigInteger reward = performance.multiplyAndFloor(optimal);

        BigInteger cost = pool.getFixedCost();
        Ratio margin = registeredMargin.apply(pool);
        checkMargin(margin);
        if (protocolMajor >= 12) {
            cost = cost.max(minPoolCost);
            margin = margin.max(minPoolMargin);
        }

        // Floor each payout separately. Keep the uncapped stake in the denominator.
        BigInteger remainder = reward.subtract(cost).max(ZERO);
        BigInteger nonMargin = margin.denominator().subtract(margin.numerator());
        BigInteger denominator = stake.multiply(margin.denominator());
        BigInteger ownerShare = stake.multiply(margin.numerator()).add(owners.multiply(nonMargin));
        BigInteger operator = remainder.signum() == 0 ? reward
                : cost.add(remainder.multiply(ownerShare).divide(denominator));

        BigInteger unspendable = ZERO;
        String address = pool.getRewardAddress();
        if (!registeredAccounts.contains(address) || deregisteredAccounts.contains(address)
                || lateDeregisteredAccounts.contains(address)) {
            unspendable = operator;
            operator = ZERO;
        }
        BigInteger memberNumerator = remainder.multiply(nonMargin);
        BigInteger distributed = operator;
        HashSet<Reward> members = new HashSet<>();
        for (Delegator member : pool.getDelegators()) {
            String credential = member.getStakeAddress();
            if (pool.getOwners().contains(credential)) {
                continue;
            }
            BigInteger amount = remainder.signum() == 0 ? ZERO
                    : memberNumerator.multiply(member.getActiveStake()).divide(denominator);
            if (deregisteredAccounts.contains(credential) || lateDeregisteredAccounts.contains(credential)) {
                unspendable = unspendable.add(amount);
                amount = ZERO;
            }
            members.add(Reward.builder().stakeAddress(credential).amount(amount).build());
            distributed = distributed.add(amount);
        }

        return PoolRewardCalculationResult.builder()
                .epoch(pool.getEpoch()).poolId(pool.getPoolId()).rewardAddress(address)
                .poolOwnerStakeAddresses(pool.getOwners()).poolCost(cost)
                .poolMargin(divide(margin.numerator(), margin.denominator()))
                .apparentPoolPerformance(divide(performance.numerator(), performance.denominator()))
                .optimalPoolReward(optimal).poolReward(reward).operatorReward(operator)
                .memberRewards(members).distributedPoolReward(distributed)
                .unspendableEarnedRewards(unspendable).build();
    }
}
