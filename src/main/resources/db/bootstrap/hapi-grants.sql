-- HAPI 8.2.0. Fail on missing objects and leave new objects inaccessible by default.
GRANT SELECT, INSERT ON hapi.hfj_partition TO gh_provisioner;
GRANT SELECT ON hapi.hfj_partition TO gh_runtime;
GRANT SELECT, INSERT, UPDATE ON hapi.hfj_resource, hapi.hfj_res_ver,
    hapi.hfj_tag_def, hapi.hfj_forced_id TO gh_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON
    hapi.hfj_res_link, hapi.hfj_res_param_present, hapi.hfj_res_tag,
    hapi.hfj_res_search_url, hapi.hfj_history_tag,
    hapi.hfj_idx_cmb_tok_nu, hapi.hfj_idx_cmp_string_uniq,
    hapi.hfj_spidx_coords, hapi.hfj_spidx_date, hapi.hfj_spidx_number,
    hapi.hfj_spidx_quantity, hapi.hfj_spidx_quantity_nrml, hapi.hfj_spidx_string,
    hapi.hfj_spidx_token, hapi.hfj_spidx_uri, hapi.hfj_search,
    hapi.hfj_search_include, hapi.hfj_search_result TO gh_runtime;
GRANT USAGE ON SEQUENCE hapi.seq_resource_id, hapi.seq_resource_history_id,
    hapi.seq_forcedid_id, hapi.seq_historytag_id, hapi.seq_idxcmbtoknu_id,
    hapi.seq_idxcmpstruniq_id, hapi.seq_reslink_id, hapi.seq_resparmpresent_id,
    hapi.seq_restag_id, hapi.seq_search, hapi.seq_search_inc, hapi.seq_search_res,
    hapi.seq_spidx_coords, hapi.seq_spidx_date, hapi.seq_spidx_number,
    hapi.seq_spidx_quantity, hapi.seq_spidx_quantity_nrml, hapi.seq_spidx_string,
    hapi.seq_spidx_token, hapi.seq_spidx_uri, hapi.seq_tagdef_id TO gh_runtime;
GRANT SELECT, INSERT ON hapi.hfj_spidx_identity TO gh_runtime;
GRANT USAGE ON SEQUENCE hapi.seq_spidx_identity TO gh_runtime;
-- Startup polls for pending work. No bulk or reindex administration.
GRANT SELECT ON hapi.bt2_job_instance, hapi.hfj_blk_import_job, hapi.hfj_res_reindex_job TO gh_runtime;
GRANT SELECT ON hapi.trm_concept, hapi.trm_valueset TO gh_runtime;
GRANT SELECT (version, success) ON hapi."HFJ_MIGRATION" TO gh_runtime;
