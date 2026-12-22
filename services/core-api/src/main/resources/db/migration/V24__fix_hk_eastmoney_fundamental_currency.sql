-- Eastmoney PC_HKF10 GetZYZB reports HK summary metrics in CNY (元),
-- previously persisted as HKD due to the adapter's default fallback.
UPDATE fundamental_snapshots
SET currency = 'CNY'
WHERE market = 'HK_STOCK'
  AND source = 'EASTMONEY'
  AND currency = 'HKD';
