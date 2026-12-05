-- Independent target oracle. This does not read CF execution status to infer business success.
SELECT json_build_object(
 'draft', (SELECT row_to_json(d) FROM (SELECT scope,campaign_id,revision,state,content_digest,content_text
             FROM campaign_draft WHERE scope=:'scope' AND campaign_id=:'campaign_id') d),
 'publications', COALESCE((SELECT json_agg(p ORDER BY publication_id) FROM
             (SELECT scope,campaign_id,business_key,publication_id,content_digest,from_revision,published_revision,published_at
              FROM campaign_publication WHERE scope=:'scope' AND campaign_id=:'campaign_id') p),'[]'::json),
 'receipts', COALESCE((SELECT json_agg(r ORDER BY business_key) FROM
             (SELECT scope,business_key,resource_key,intent_digest,result_text
              FROM cfa_business_receipt WHERE scope=:'scope' AND resource_key=:'campaign_id') r),'[]'::json)
);
