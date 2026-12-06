-- annual SIP step-up
ALTER TABLE sip_mandates ADD COLUMN step_up_percent NUMERIC(5,2) DEFAULT 0;
