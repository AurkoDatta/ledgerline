-- Database roles for Ledgerline. Runs once, as the superuser, when the data
-- directory is first initialised. Passwords come from environment variables.
-- Table grants live in the Flyway migrations, next to the tables they cover.

\getenv db_name POSTGRES_DB
\getenv owner_password LEDGERLINE_OWNER_PASSWORD
\getenv app_password LEDGERLINE_APP_PASSWORD
\getenv relay_password LEDGERLINE_RELAY_PASSWORD
\getenv consumer_password LEDGERLINE_CONSUMER_PASSWORD
\getenv checker_password LEDGERLINE_CHECKER_PASSWORD

CREATE ROLE ledgerline_owner LOGIN PASSWORD :'owner_password';
CREATE ROLE ledgerline_app LOGIN PASSWORD :'app_password';
CREATE ROLE ledgerline_relay LOGIN PASSWORD :'relay_password';
CREATE ROLE ledgerline_consumer LOGIN PASSWORD :'consumer_password';
CREATE ROLE ledgerline_checker LOGIN PASSWORD :'checker_password';

-- The owner creates the schemas and runs Flyway.
GRANT CREATE ON DATABASE :"db_name" TO ledgerline_owner;

-- Timeouts, ordered so the server gives up before the client does.
ALTER ROLE ledgerline_app SET lock_timeout = '2s';
ALTER ROLE ledgerline_app SET statement_timeout = '5s';
ALTER ROLE ledgerline_app SET transaction_timeout = '6s';
ALTER ROLE ledgerline_app SET idle_in_transaction_session_timeout = '10s';

ALTER ROLE ledgerline_relay SET statement_timeout = '5s';
ALTER ROLE ledgerline_relay SET transaction_timeout = '30s';
ALTER ROLE ledgerline_relay SET idle_in_transaction_session_timeout = '30s';

ALTER ROLE ledgerline_consumer SET statement_timeout = '5s';
ALTER ROLE ledgerline_consumer SET transaction_timeout = '20s';
