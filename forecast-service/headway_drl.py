"""
MetroMind KMRL - DRL headway optimizer (prototype)

A PPO agent picks the departure headway (5-15 min) for each hour of the
service day. Reward follows the SRS formulation:
    R = -(alpha * waiting time) - (beta * congestion) - (gamma * traction energy)
Demand is synthetic (twin rush-hour bell curves); the agent only sees a NOISY
forecast, mimicking the XGBoost forecast-service output.
"""
import numpy as np
import gymnasium as gym
from gymnasium import spaces
from stable_baselines3 import PPO

CAPACITY = 975                 # CAF Urbos trainset capacity
HOURS = list(range(6, 22))     # 06:00 - 22:00 -> 16 decisions per episode
HEADWAYS = list(range(5, 16))  # action space: 5..15 minutes
ALPHA, BETA, GAMMA = 1.0, 4.0, 1.5


def true_demand(hour):
    """Passengers/hour: base load + morning (8:30) and evening (18:00) peaks."""
    return (1200
            + 7500 * np.exp(-((hour - 8.5) ** 2) / (2 * 1.0 ** 2))
            + 7500 * np.exp(-((hour - 18.0) ** 2) / (2 * 1.2 ** 2)))


def reward_terms(demand, headway):
    trains = 60 / headway
    wait = (headway / 2) / 7.5                               # avg wait, normalised
    load = demand / (trains * CAPACITY)
    crowd = max(0.0, load - 0.85)                            # penalty above 85% load
    energy = trains / 12                                     # vs. 5-min headway
    return wait, crowd, energy


class HeadwayEnv(gym.Env):
    def __init__(self, seed=None):
        super().__init__()
        self.action_space = spaces.Discrete(len(HEADWAYS))
        self.observation_space = spaces.Box(0.0, 2.0, shape=(3,), dtype=np.float32)
        self.rng = np.random.default_rng(seed)

    def _obs(self):
        h = HOURS[self.t]
        forecast = true_demand(h) * (1 + self.rng.normal(0, 0.08))
        return np.array([h / 24, forecast / 10000, self.prev_headway / 15], dtype=np.float32)

    def reset(self, seed=None, options=None):
        super().reset(seed=seed)
        self.t, self.prev_headway = 0, 10
        return self._obs(), {}

    def step(self, action):
        headway = HEADWAYS[int(action)]
        actual = true_demand(HOURS[self.t]) * self.rng.lognormal(0, 0.1)
        wait, crowd, energy = reward_terms(actual, headway)
        reward = -(ALPHA * wait + BETA * crowd + GAMMA * energy)
        self.prev_headway = headway
        self.t += 1
        done = self.t >= len(HOURS)
        obs = self._obs() if not done else np.zeros(3, dtype=np.float32)
        return obs, reward, done, False, {"wait": wait, "crowd": crowd, "headway": headway}


def evaluate(policy_fn, episodes=200, seed=123):
    env = HeadwayEnv(seed)
    totals, waits, crowds = [], [], []
    for _ in range(episodes):
        obs, _ = env.reset()
        done, total, w, c = False, 0.0, 0.0, 0.0
        while not done:
            obs, r, done, _, info = env.step(policy_fn(obs))
            total += r; w += info["wait"]; c += info["crowd"]
        totals.append(total); waits.append(w / len(HOURS)); crowds.append(c)
    return np.mean(totals), np.mean(waits), np.mean(crowds)


if __name__ == "__main__":
    model = PPO("MlpPolicy", HeadwayEnv(seed=0), learning_rate=3e-4,
                n_steps=512, batch_size=64, seed=0, verbose=0)
    model.learn(total_timesteps=60_000)
    model.save("ppo_headway")

    fixed = lambda obs: HEADWAYS.index(10)                    # baseline: fixed 10-min headway
    drl = lambda obs: int(model.predict(obs, deterministic=True)[0])

    print(f"{'Policy':<16}{'Total reward':>14}{'Avg wait (norm)':>18}{'Crowding penalty':>18}")
    for name, fn in [("Fixed 10-min", fixed), ("PPO (DRL)", drl)]:
        r, w, c = evaluate(fn)
        print(f"{name:<16}{r:>14.2f}{w:>18.3f}{c:>18.3f}")

    print("\nLearned headway by hour:")
    env = HeadwayEnv(seed=1); obs, _ = env.reset()
    for h in HOURS:
        a = int(model.predict(obs, deterministic=True)[0])
        print(f"  {h:02d}:00  demand~{true_demand(h):6.0f}/hr  ->  {HEADWAYS[a]:>2} min")
        obs, *_ = env.step(a)
