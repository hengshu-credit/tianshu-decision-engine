SET NAMES utf8mb4;

-- 偏移天数来自生产五参项目的合成样本，使固定用例在不同日期运行时结果一致。
CREATE TABLE IF NOT EXISTS repayment_sample (
    applicant_id VARCHAR(32) PRIMARY KEY COMMENT '合成借款人证件号码',
    applicant_phone VARCHAR(20) NOT NULL COMMENT '合成借款人手机号码',
    contact_phone VARCHAR(20) NOT NULL COMMENT '合成联系人手机号码',
    root_rule_id INT NOT NULL COMMENT '还款计划对应的根规则编号',
    instalment_no INT NOT NULL COMMENT '还款计划的分期期数',
    due_days_ago INT NOT NULL COMMENT '应还日期距离查询日的天数',
    paid_days_ago INT NULL COMMENT '实还日期距离查询日的天数，空表示未结清'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='内部准入合成还款计划样本';

INSERT INTO repayment_sample VALUES
    ('110105199001010010','13800002001','13900002101',1,1,9,NULL),
    ('110105199001010029','13800002002','13900002102',1,2,90,20),
    ('110105199001010037','13800002003','13900002103',1,2,80,20),
    ('110105199001010045','13800002004','13900002104',1,1,34,15),
    ('110105199001010053','13800002005','13900002105',1,1,30,15),
    ('110105199001010061','13800002006','13900002106',1,2,50,10),
    ('11010519900101007X','13800002007','13900002107',0,1,50,10),
    ('110105199001010088','13800002008','13900002108',1,1,0,NULL)
ON DUPLICATE KEY UPDATE applicant_id=repayment_sample.applicant_id;

CREATE OR REPLACE SQL SECURITY INVOKER VIEW repayment_plan AS
SELECT applicant_id, applicant_phone, contact_phone, root_rule_id, instalment_no,
       DATE_SUB(CURRENT_DATE(), INTERVAL due_days_ago DAY) AS due_date,
       DATE_SUB(CURRENT_DATE(), INTERVAL paid_days_ago DAY) AS paid_date
FROM repayment_sample;

CREATE TABLE IF NOT EXISTS complaint (
    complaint_id INT PRIMARY KEY COMMENT '合成投诉或咨询记录编号',
    applicant_id VARCHAR(32) NOT NULL COMMENT '合成申请人证件号码',
    applicant_phone VARCHAR(20) NOT NULL COMMENT '合成申请人手机号码',
    reason VARCHAR(32) NOT NULL COMMENT '处理事项类别，如监管投诉或日常咨询'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='内部准入合成投诉及咨询记录';

INSERT INTO complaint VALUES
    (1,'11010519900101031X','13800002031','监管投诉'),
    (2,'11010519900101031X','13800002031','日常咨询'),
    (3,'110105199001010328','13800002032','日常咨询')
ON DUPLICATE KEY UPDATE complaint_id=complaint.complaint_id;
