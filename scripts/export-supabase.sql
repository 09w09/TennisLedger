-- Run in the web edition's Supabase SQL Editor. Copy the single result value
-- into a UTF-8 .json file. This query only reads ledger data.
select jsonb_build_object(
  'format', 'tennisledger-supabase',
  'version', 1,
  'ledgers', coalesce((
    select jsonb_agg(jsonb_build_object(
      'id', id::text,
      'name', name,
      'created_at', created_at,
      'deleted_at', deleted_at
    ) order by id)
    from public.ledgers
  ), '[]'::jsonb),
  'members', coalesce((
    select jsonb_agg(jsonb_build_object(
      'id', id::text,
      'ledger_id', ledger_id::text,
      'name', name,
      'balance', balance::text,
      'created_at', created_at
    ) order by id)
    from public.members
  ), '[]'::jsonb),
  'transactions', coalesce((
    select jsonb_agg(jsonb_build_object(
      'id', id::text,
      'ledger_id', ledger_id::text,
      'member_id', member_id::text,
      'member_name', member_name,
      'amount', amount::text,
      'balance_before', balance_before::text,
      'balance_after', balance_after::text,
      'note', note,
      'created_at', created_at
    ) order by id)
    from public.transactions
  ), '[]'::jsonb)
) as tennisledger_backup;
